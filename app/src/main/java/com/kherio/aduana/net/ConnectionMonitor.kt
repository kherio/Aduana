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

    class Snapshot(val conns: List<Conn>, val listeners: List<Listener>)

    fun snapshot(): Snapshot {
        val res = Shell.cmd(
            "for f in tcp tcp6 udp udp6; do echo \"#\$f\"; cat /proc/net/\$f; done"
        ).exec()
        val conns = ArrayList<Conn>()
        val listeners = ArrayList<Listener>()
        var file = ""
        for (line in res.out) {
            if (line.startsWith("#")) {
                file = line.substring(1)
                continue
            }
            parse(line, file, conns, listeners)
        }
        return Snapshot(
            conns
                .distinctBy { it.key }
                .sortedWith(compareBy({ it.label.lowercase() }, { it.remoteIp }, { it.remotePort })),
            listeners
                .distinctBy { "${it.proto}|${it.uid}|${it.localIp}|${it.localPort}" }
                .sortedWith(compareBy({ it.label.lowercase() }, { it.localPort }))
        )
    }

    private fun parse(line: String, file: String, conns: MutableList<Conn>, listeners: MutableList<Listener>) {
        val p = line.trim().split(WS)
        if (p.size < 10 || p[0] == "sl") return
        val v6 = file.endsWith("6")
        val proto = file.removeSuffix("6").uppercase()

        val loc = addr(p[1], v6) ?: return
        val rem = addr(p[2], v6) ?: return
        val st = p[3].uppercase()
        val uid = p[7].toIntOrNull() ?: return

        // Listening TCP sockets (0A) and unconnected UDP sockets (remote port 0).
        val listening = if (proto == "TCP") st == "0A" else rem.second == 0
        if (listening) {
            if (loc.second == 0) return
            val (pkg, label) = appFor(uid)
            val ip = loc.first.hostAddress ?: return
            listeners += Listener(proto, uid, pkg, label, ip, loc.second, !loc.first.isLoopbackAddress)
            return
        }

        if (rem.first.isAnyLocalAddress || rem.first.isLoopbackAddress) return
        if (loc.first.isLoopbackAddress) return
        // Skip closed sockets and TIME_WAIT (uid is always 0 there).
        if (proto == "TCP" && (st == "07" || st == "06")) return
        val state = if (proto == "TCP") TCP_STATES[st] ?: st else "UDP"

        val host = rem.first.hostAddress ?: return
        val (pkg, label) = appFor(uid)
        conns += Conn(proto, uid, pkg, label, host, rem.second, state)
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
