package com.kherio.aduana

import android.content.Context
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.net.Conn
import com.kherio.aduana.net.DnsParser
import com.kherio.aduana.net.DomainCache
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
    val dnsState = MutableStateFlow("off")

    /** Bumped whenever the IP -> domain cache learns something, so the UI can refresh names. */
    val domainVersion = MutableStateFlow(0)

    private val seen = Collections.synchronizedSet(HashSet<String>())
    private var refs = 0
    private var pollJob: Job? = null
    private var reader: NflogReader? = null
    private var dnsReader: NflogReader? = null
    private var expireJob: Job? = null
    private var reapplyJob: Job? = null

    @Synchronized
    fun init(ctx: Context) {
        if (!::app.isInitialized) {
            app = ctx.applicationContext
            monitor = ConnectionMonitor(app)
        }
    }

    fun appFor(uid: Int): Pair<String?, String> = monitor.appFor(uid)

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
            expireJob = scope.launch {
                while (isActive) {
                    expireRules()
                    delay(15000)
                }
            }
        }
    }

    @Synchronized
    fun release() {
        if (refs > 0) refs--
        if (refs == 0) {
            pollJob?.cancel()
            pollJob = null
            expireJob?.cancel()
            expireJob = null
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

    /** Deletes rules whose time is up and re-applies the rest (the kernel side expires by itself). */
    private suspend fun expireRules() {
        val dao = AppDatabase.get(app).rules()
        val now = System.currentTimeMillis()
        val dead = dao.allOnce().filter { it.expiresAt != null && it.expiresAt <= now }
        if (dead.isEmpty()) return
        dead.forEach { dao.delete(it) }
        IptablesEngine.apply(app, dao.allOnce(), Prefs.nflogEnabled(app))
    }

    /** A watched domain got a new address: rebuild the rules shortly (debounced). */
    private fun scheduleReapply() {
        reapplyJob?.cancel()
        reapplyJob = scope.launch {
            delay(3000)
            IptablesEngine.apply(app, AppDatabase.get(app).rules().allOnce(), Prefs.nflogEnabled(app))
        }
    }

    private fun onDns(pkt: ByteArray) {
        var changed = false
        var watchedHit = false
        for ((name, ip) in DnsParser.parse(pkt)) {
            if (DomainCache.put(name, ip)) {
                changed = true
                if (DomainCache.isWatched(name)) watchedHit = true
            }
        }
        if (changed) domainVersion.update { it + 1 }
        if (watchedHit) scheduleReapply()
    }

    private suspend fun startReader() {
        reader?.stop()
        reader = null
        dnsReader?.stop()
        dnsReader = null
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
        if (!IptablesEngine.hasNflogRule() ||
            (Prefs.domainsEnabled(app) && !IptablesEngine.hasDnsRule())
        ) {
            IptablesEngine.apply(app, AppDatabase.get(app).rules().allOnce(), true)
        }
        nflogState.value = "iniciando…"
        val r = NflogReader(
            helper.absolutePath, IptablesEngine.NFLOG_GROUP, ::onNflog
        ) { nflogState.value = it }
        reader = r
        r.start()

        if (Prefs.domainsEnabled(app)) {
            dnsState.value = "iniciando…"
            val d = NflogReader(
                helper.absolutePath, IptablesEngine.DNS_GROUP, { _, _, _, _ -> },
                { dnsState.value = it }, raw = true, killAll = false, onRaw = ::onDns
            )
            dnsReader = d
            d.start()
        } else {
            dnsState.value = "off"
        }
    }

    private fun stopReader() {
        dnsReader?.stop()
        dnsReader = null
        reader?.stop()
        reader = null
        nflogState.value = "off"
        dnsState.value = "off"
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
            System.currentTimeMillis(), c.label, c.pkg, c.proto, c.remote(), c.remoteIp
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
