package com.kherio.aduana.net

import com.topjohnwu.superuser.Shell
import kotlin.concurrent.thread

/**
 * Runs the native `nflogger` helper as root and turns its stdout lines into callbacks.
 *
 * Normal mode: "<uid> <proto> <ip> <port>" -> [onEvent]. Raw mode ([raw] = true): "P <hex>" with
 * the packet bytes -> [onRaw] (used for DNS responses).
 *
 * [killAll] = true (the main reader) first kills every stale helper of any group; the other
 * readers only replace their own previous instance, found through a pid file.
 */
class NflogReader(
    private val path: String,
    private val group: Int,
    private val onEvent: (uid: Int, proto: String, ip: String, port: Int) -> Unit,
    private val onState: (String) -> Unit,
    private val raw: Boolean = false,
    private val killAll: Boolean = true,
    private val onRaw: ((ByteArray) -> Unit)? = null
) {
    @Volatile
    private var proc: Process? = null

    @Volatile
    private var stopped = false

    private val pidFile get() = "/data/local/tmp/aduana_nflog_$group.pid"

    /** Shell snippet that kills the previous helper recorded in the pid file (if it is really one). */
    private fun killPrevious(): String =
        "P=$pidFile; if [ -f \$P ] && grep -q nflogger /proc/\$(cat \$P)/cmdline 2>/dev/null; " +
            "then kill \$(cat \$P); sleep 0.3; fi; "

    fun start() {
        thread(name = "nflog-reader-$group", isDaemon = true) {
            try {
                val pre = if (killAll) "pkill -x libnflogger.so; " else killPrevious()
                val cmd = pre + "echo \$\$ > $pidFile; exec '$path' $group" + if (raw) " raw" else ""
                val p = ProcessBuilder("su", "-c", cmd).start()
                proc = p
                val err = StringBuilder()
                val errThread = thread(isDaemon = true) {
                    p.errorStream.bufferedReader().forEachLine {
                        if (err.length < 300) err.append(it).append(' ')
                    }
                }
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (line == "READY") onState("activo") else parse(line)
                }
                val code = p.waitFor()
                errThread.join(500)
                if (!stopped) {
                    onState("error: " + err.toString().trim().ifEmpty { "el helper terminó (código $code)" })
                }
            } catch (e: Exception) {
                if (!stopped) onState("error: ${e.message}")
            }
        }
    }

    /** Must be called off the main thread (runs a root command). */
    fun stop() {
        stopped = true
        proc?.destroy()
        if (killAll) Shell.cmd("pkill -x libnflogger.so").exec()
        else Shell.cmd(killPrevious().replace("sleep 0.3; ", "")).exec()
    }

    private fun parse(line: String) {
        if (raw) {
            if (!line.startsWith("P ")) return
            val hex = line.substring(2)
            if (hex.length % 2 != 0) return
            val b = ByteArray(hex.length / 2)
            for (i in b.indices) {
                b[i] = ((Character.digit(hex[2 * i], 16) shl 4) or Character.digit(hex[2 * i + 1], 16)).toByte()
            }
            onRaw?.invoke(b)
            return
        }
        val p = line.split(' ')
        if (p.size != 4) return
        val uid = p[0].toLongOrNull()?.toInt() ?: return
        val port = p[3].toIntOrNull() ?: return
        onEvent(uid, p[1], p[2], port)
    }
}
