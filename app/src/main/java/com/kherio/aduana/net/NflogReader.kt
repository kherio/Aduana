package com.kherio.aduana.net

import com.topjohnwu.superuser.Shell
import kotlin.concurrent.thread

/**
 * Runs the native `nflogger` helper as root and turns its stdout lines
 * ("<uid> <proto> <ip> <port>") into callbacks.
 */
class NflogReader(
    private val path: String,
    private val group: Int,
    private val onEvent: (uid: Int, proto: String, ip: String, port: Int) -> Unit,
    private val onState: (String) -> Unit
) {
    @Volatile
    private var proc: Process? = null

    @Volatile
    private var stopped = false

    fun start() {
        thread(name = "nflog-reader", isDaemon = true) {
            try {
                // Kill any stale helper first: only one reader can own the NFLOG group.
                val p = ProcessBuilder("su", "-c", "pkill -x libnflogger.so; exec '$path' $group")
                    .start()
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
        Shell.cmd("pkill -x libnflogger.so").exec()
    }

    private fun parse(line: String) {
        val p = line.split(' ')
        if (p.size != 4) return
        val uid = p[0].toLongOrNull()?.toInt() ?: return
        val port = p[3].toIntOrNull() ?: return
        onEvent(uid, p[1], p[2], port)
    }
}
