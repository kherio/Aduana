package com.kherio.aduana

import android.content.Context
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.net.Conn
import com.kherio.aduana.net.ConnectionMonitor
import com.kherio.aduana.net.IptablesEngine
import com.kherio.aduana.net.LogEntry
import com.kherio.aduana.net.NflogReader
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Process-wide connection watcher, shared by the UI and the background service.
 * Two sources feed the same log: 2 s polling of /proc/net and the NFLOG reader (which catches
 * short-lived connections the polling misses). It runs while at least one client has called
 * [acquire] (the visible UI and/or the foreground service).
 */
object Engine {
    private lateinit var app: Context
    private lateinit var monitor: ConnectionMonitor

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** All reader start/stop work goes through one thread so it can never interleave. */
    private val ctl = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    val connections = MutableStateFlow<List<Conn>>(emptyList())
    val log = MutableStateFlow<List<LogEntry>>(emptyList())
    val rootOk = MutableStateFlow<Boolean?>(null)
    val nflogState = MutableStateFlow("off")

    private val seen = Collections.synchronizedSet(HashSet<String>())
    private var refs = 0
    private var pollJob: Job? = null
    private var reader: NflogReader? = null

    @Synchronized
    fun init(ctx: Context) {
        if (!::app.isInitialized) {
            app = ctx.applicationContext
            monitor = ConnectionMonitor(app)
        }
    }

    @Synchronized
    fun acquire() {
        refs++
        if (refs == 1) {
            pollJob = scope.launch {
                rootOk.value = Shell.getShell().isRoot
                if (rootOk.value != true) return@launch
                while (isActive) {
                    poll()
                    delay(2000)
                }
            }
            scope.launch(ctl) { startReader() }
        }
    }

    @Synchronized
    fun release() {
        if (refs > 0) refs--
        if (refs == 0) {
            pollJob?.cancel()
            pollJob = null
            scope.launch(ctl) { stopReader() }
        }
    }

    /** Re-reads the NFLOG preference (call after changing it). */
    fun restartReader() {
        scope.launch(ctl) {
            stopReader()
            if (synchronized(this@Engine) { refs > 0 }) startReader()
        }
    }

    private suspend fun startReader() {
        reader?.stop()
        reader = null
        if (!Prefs.nflogEnabled(app)) {
            nflogState.value = "off"
            return
        }
        if (!Shell.getShell().isRoot) return
        val helper = File(app.applicationInfo.nativeLibraryDir, "libnflogger.so")
        if (!helper.exists()) {
            nflogState.value = "no disponible (este APK no incluye el helper)"
            return
        }
        // Make sure the NFLOG rule is installed (e.g. rules from an older version).
        if (!IptablesEngine.hasNflogRule()) {
            IptablesEngine.apply(app, AppDatabase.get(app).rules().allOnce(), true)
        }
        nflogState.value = "iniciando…"
        val r = NflogReader(
            helper.absolutePath, IptablesEngine.NFLOG_GROUP, ::onNflog
        ) { nflogState.value = it }
        reader = r
        r.start()
    }

    private fun stopReader() {
        reader?.stop()
        reader = null
        nflogState.value = "off"
    }

    private fun poll() {
        val snap = monitor.snapshot()
        connections.value = snap
        snap.forEach { record(it) }
    }

    private fun onNflog(uid: Int, proto: String, ip: String, port: Int) {
        val (pkg, label) = monitor.appFor(uid)
        record(Conn(proto, uid, pkg, label, ip, port, "NEW"))
    }

    /** Logs a connection the first time it is seen and raises the "new app" notification. */
    private fun record(c: Conn) {
        if (!seen.add(c.key)) return
        val entry = LogEntry(
            System.currentTimeMillis(), c.label, c.pkg, c.proto, c.remote()
        )
        log.update { (listOf(entry) + it).take(500) }

        val pkg = c.pkg
        if (pkg != null && c.uid >= 10000 && pkg != app.packageName &&
            Prefs.notifyEnabled(app) && Prefs.markKnown(app, pkg)
        ) {
            Notifier.newApp(app, c)
        }
    }
}
