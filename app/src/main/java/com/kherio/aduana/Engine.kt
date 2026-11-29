package com.kherio.aduana

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.data.HostRow
import com.kherio.aduana.data.LogRow
import com.kherio.aduana.net.Listener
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
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Process-wide connection watcher, shared by the UI and the background service.
 * Two sources feed the same log: 2 s polling of /proc/net and the NFLOG reader (which catches
 * short-lived connections the polling misses). It runs while at least one client has called
 * [acquire] (the visible UI and/or the foreground service).
 */
object Engine {
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    private lateinit var app: Context
    private lateinit var monitor: ConnectionMonitor

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** All reader start/stop work goes through one thread so it can never interleave. */
    private val ctl = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    val connections = MutableStateFlow<List<Conn>>(emptyList())
    val log = MutableStateFlow<List<LogEntry>>(emptyList())
    val rootOk = MutableStateFlow<Boolean?>(null)
    val nflogState = MutableStateFlow("off")
    val listeners = MutableStateFlow<List<Listener>>(emptyList())

    /** Packets matched per rule id (see IptablesEngine.totalCounters; STRICT_ID = strict mode). */
    val counters = MutableStateFlow<Map<Long, Long>>(emptyMap())

    /** IP -> host name learned from SNI / DNS captures. */
    private val hosts = ConcurrentHashMap<String, String>()

    @Volatile
    private var domainRules: List<String> = emptyList()

    @Volatile
    private var hasScreenOffRules = false

    private val seen = Collections.synchronizedSet(HashSet<String>())
    private var refs = 0
    private var pollJob: Job? = null
    private var reader: NflogReader? = null

    @Synchronized
    fun init(ctx: Context) {
        if (!::app.isInitialized) {
            app = ctx.applicationContext
            monitor = ConnectionMonitor(app)
            val db = AppDatabase.get(app)
            scope.launch {
                db.log().prune(System.currentTimeMillis() - Prefs.retentionDays(app) * DAY_MS)
                db.hosts().prune(System.currentTimeMillis() - 14 * DAY_MS)
                db.hosts().recent(5000).forEach { hosts.putIfAbsent(it.ip, it.host) }
            }
            scope.launch {
                db.rules().all().collect { rules ->
                    domainRules = rules.filter { it.enabled }
                        .mapNotNull { r -> r.domain?.let { IptablesEngine.normalizeDomain(it) } }
                        .distinct()
                    hasScreenOffRules = rules.any { it.enabled && it.screenOffOnly }
                }
            }
            registerScreenReceiver()
        }
    }

    /** Screen-off rules are added / removed when the screen state changes. */
    private fun registerScreenReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (!hasScreenOffRules) return
                // Keep the CPU awake long enough to rewrite the rules.
                val wl = c.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aduana:screen")
                wl.acquire(20_000)
                Firewall.requestApply(c, 300)
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(r, f)
        }
    }

    // ---- host names ----------------------------------------------------------------------

    private fun norm(ip: String): String {
        if (':' !in ip) return ip
        return try {
            InetAddress.getByName(ip).hostAddress ?: ip
        } catch (e: Exception) {
            ip
        }
    }

    fun hostOf(ip: String): String? = hosts[norm(ip)]

    /** IPs known (learned) for [domain] or any of its sub-domains. */
    fun ipsForDomain(domain: String): List<String> {
        val suffix = ".$domain"
        return hosts.entries.filter { it.value == domain || it.value.endsWith(suffix) }.map { it.key }
    }

    private fun onHost(rawIp: String, host: String) {
        val ip = norm(rawIp)
        if (hosts.put(ip, host) == host) return
        val now = System.currentTimeMillis()
        val db = AppDatabase.get(app)
        scope.launch {
            db.hosts().upsert(HostRow(ip, host, now))
            db.log().fillHost(ip, host, now - 5 * 60_000L)
        }
        // A learned IP of a domain with a rule: add it to the firewall.
        if (domainRules.any { host == it || host.endsWith(".$it") }) {
            Firewall.requestApply(app, 2500)
        }
    }

    /** Deletes rules whose time is up and rebuilds the rest (the kernel side expires by itself). */
    private suspend fun expireRules() {
        try {
            val dao = AppDatabase.get(app).rules()
            val now = System.currentTimeMillis()
            val dead = dao.allOnce().filter { it.expiresAt != null && it.expiresAt <= now }
            if (dead.isEmpty()) return
            dead.forEach { dao.delete(it) }
            Firewall.requestApply(app, 500)
        } catch (e: Exception) {
            // database busy: try again on the next round
        }
    }

    fun appFor(uid: Int): Pair<String?, String> = monitor.appFor(uid)

    /** Refreshes [counters] (call from a background thread). */
    fun refreshCounters() {
        counters.value = IptablesEngine.totalCounters(app)
    }

    @Synchronized
    fun acquire() {
        refs++
        if (refs == 1) {
            pollJob = scope.launch {
                rootOk.value = Shell.getShell().isRoot
                if (rootOk.value != true) return@launch
                var tick = 0
                while (isActive) {
                    if (tick % 8 == 0) expireRules()
                    poll()
                    if (tick++ % 3 == 0) refreshCounters()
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
        val capture = Prefs.captureHosts(app)
        if (!IptablesEngine.hasNflogRules(capture)) Firewall.applyNow(app)
        nflogState.value = "iniciando…"
        val r = NflogReader(
            helper.absolutePath,
            IptablesEngine.NFLOG_GROUP,
            if (capture) IptablesEngine.SNI_GROUP else 0,
            if (capture) IptablesEngine.DNS_GROUP else 0,
            ::onNflog, ::onHost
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
        val conns = snap.conns.map { it.copy(host = hostOf(it.remoteIp)) }
        connections.value = conns
        listeners.value = snap.listeners
        conns.forEach { record(it) }
    }

    private fun onNflog(uid: Int, proto: String, ip: String, port: Int) {
        val (pkg, label) = monitor.appFor(uid)
        record(Conn(proto, uid, pkg, label, ip, port, "NEW", hostOf(ip)))
    }

    /** Logs a connection the first time it is seen and raises the "new app" notification. */
    private fun record(c: Conn) {
        if (seen.size > 50_000) seen.clear()
        if (!seen.add(c.key)) return
        val now = System.currentTimeMillis()
        val entry = LogEntry(now, c.label, c.pkg, c.proto, c.display())
        log.update { (listOf(entry) + it).take(500) }
        val row = LogRow(
            time = now, label = c.label, pkg = c.pkg, proto = c.proto,
            ip = norm(c.remoteIp), port = c.remotePort, host = c.host
        )
        scope.launch { AppDatabase.get(app).log().insert(row) }

        val pkg = c.pkg
        if (pkg != null && c.uid >= 10000 && pkg != app.packageName &&
            Prefs.notifyEnabled(app) && Prefs.markKnown(app, pkg)
        ) {
            Notifier.newApp(app, c)
        }
    }
}
