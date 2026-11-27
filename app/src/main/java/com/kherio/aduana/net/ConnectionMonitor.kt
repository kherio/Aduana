package com.kherio.aduana.net

import android.content.Context
import com.topjohnwu.superuser.Shell
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads the kernel socket tables (/proc/net/{tcp,tcp6,udp,udp6}) through a root shell
 * (apps cannot read them directly since Android 10) and maps each socket's UID to an app.
 *
 * Limitation: polling only sees connections that are alive when the snapshot is taken.
 * Very short-lived connections can be missed (planned fix: NFLOG).
 */
class ConnectionMonitor(ctx: Context) {
    private val pm = ctx.applicationContext.packageManager
    private val names = ConcurrentHashMap<Int, Pair<String?, String>>()

    fun appFor(uid: Int): Pair<String?, String> = names.getOrPut(uid) {
        @Suppress("DEPRECATION")
        val pkgs = pm.getPackagesForUid(uid)
        if (pkgs.isNullOrEmpty()) {
            null to when (uid) {
                0 -> "root"
                1000 -> "system"
                else -> "uid $uid"
            }
        } else {
            val p = pkgs[0]
            val label = try {
                pm.getApplicationInfo(p, 0).loadLabel(pm).toString()
            } catch (e: Exception) {
                p
            }
            p to label
        }
    }

    fun snapshot(): List<Conn> {
        val res = Shell.cmd(
            "for f in tcp tcp6 udp udp6; do echo \"#\$f\"; cat /proc/net/\$f; done"
        ).exec()
        val out = ArrayList<Conn>()
        var file = ""
        for (line in res.out) {
            if (line.startsWith("#")) {
                file = line.substring(1)
                continue
            }
            parse(line, file)?.let { out.add(it) }
        }
        return out
            .distinctBy { it.key }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.remoteIp }, { it.remotePort }))
    }

    private fun parse(line: String, file: String): Conn? {
        val p = line.trim().split(WS)
        if (p.size < 10 || p[0] == "sl") return null
        val v6 = file.endsWith("6")
        val proto = file.removeSuffix("6").uppercase()

        val loc = addr(p[1], v6) ?: return null
        val rem = addr(p[2], v6) ?: return null
        if (rem.first.isAnyLocalAddress || rem.first.isLoopbackAddress) return null
        if (loc.first.isLoopbackAddress) return null

        val st = p[3].uppercase()
        // Skip listening sockets, closed sockets and TIME_WAIT (uid is always 0 there).
        if (proto == "TCP" && (st == "0A" || st == "07" || st == "06")) return null
        val state = if (proto == "TCP") TCP_STATES[st] ?: st else "UDP"

        val uid = p[7].toIntOrNull() ?: return null
        val host = rem.first.hostAddress ?: return null
        val (pkg, label) = appFor(uid)
        return Conn(proto, uid, pkg, label, host, rem.second, state)
    }

    /**
     * "0100007F:1F90" -> 127.0.0.1 / 8080. Each 32-bit word of the address is printed in
     * host (little-endian) byte order, for both IPv4 (1 word) and IPv6 (4 words).
     */
    private fun addr(s: String, v6: Boolean): Pair<InetAddress, Int>? = try {
        val parts = s.split(":")
        val hex = parts[0]
        val bytes = ByteArray(if (v6) 16 else 4)
        for (w in 0 until bytes.size / 4) {
            for (b in 0 until 4) {
                val start = w * 8 + (3 - b) * 2
                bytes[w * 4 + b] = hex.substring(start, start + 2).toInt(16).toByte()
            }
        }
        InetAddress.getByAddress(bytes) to parts[1].toInt(16)
    } catch (e: Exception) {
        null
    }

    private companion object {
        val WS = Regex("\\s+")
        val TCP_STATES = mapOf(
            "01" to "ESTABLISHED", "02" to "SYN_SENT", "03" to "SYN_RECV",
            "04" to "FIN_WAIT1", "05" to "FIN_WAIT2", "08" to "CLOSE_WAIT",
            "09" to "LAST_ACK", "0B" to "CLOSING"
        )
    }
}
