package com.kherio.aduana

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.data.LogRow
import com.kherio.aduana.data.Rule
import com.kherio.aduana.data.isAppRule
import com.kherio.aduana.data.isWhitelistRule
import com.kherio.aduana.net.AppItem
import com.kherio.aduana.net.Conn
import com.kherio.aduana.net.IptablesEngine
import com.kherio.aduana.net.Listener
import com.kherio.aduana.net.LogEntry
import com.kherio.aduana.net.TrafficStats
import com.kherio.aduana.net.Usage
import com.kherio.aduana.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val dao = AppDatabase.get(ctx).rules()

    init {
        Engine.init(ctx)
    }

    val rules: StateFlow<List<Rule>> =
        dao.all().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // Live data comes from the process-wide Engine (shared with the background service).
    val connections: StateFlow<List<Conn>> = Engine.connections
    val log: StateFlow<List<LogEntry>> = Engine.log
    val rootOk: StateFlow<Boolean?> = Engine.rootOk
    val nflogState: StateFlow<String> = Engine.nflogState
    val listeners: StateFlow<List<Listener>> = Engine.listeners
    val counters: StateFlow<Map<Long, Long>> = Engine.counters

    val apps = MutableStateFlow<List<AppItem>>(emptyList())
    val status = MutableStateFlow<String?>(null)
    val nflogOn = MutableStateFlow(Prefs.nflogEnabled(ctx))
    val notifyOn = MutableStateFlow(Prefs.notifyEnabled(ctx))
    val autoUpdate = MutableStateFlow(Prefs.autoUpdateEnabled(ctx))
    val liveGrouped = MutableStateFlow(Prefs.liveGrouped(ctx))
    val captureOn = MutableStateFlow(Prefs.captureHosts(ctx))
    val strictOn = MutableStateFlow(Prefs.strictMode(ctx))
    val updateState: StateFlow<Updater.State> = Updater.state

    private var acquired = false

    /** Called from onStart: the engine polls while the UI is visible. */
    fun start() {
        if (!acquired) {
            acquired = true
            Engine.acquire()
        }
        if (apps.value.isEmpty()) {
            viewModelScope.launch(Dispatchers.IO) { loadApps() }
        }
        if (!Updater.autoCheckDone) {
            Updater.autoCheckDone = true
            if (System.currentTimeMillis() - Prefs.lastUpdateCheck(ctx) > Updater.CHECK_INTERVAL_MS) {
                checkUpdates()
            }
        }
    }

    /** Called from onStop. */
    fun stop() {
        if (acquired) {
            acquired = false
            Engine.release()
        }
    }

    fun clearStatus() {
        status.value = null
    }

    @Suppress("DEPRECATION")
    private fun loadApps() {
        val pm = ctx.packageManager
        apps.value = pm.getInstalledApplications(0)
            .filter {
                pm.checkPermission(Manifest.permission.INTERNET, it.packageName) ==
                    PackageManager.PERMISSION_GRANTED
            }
            .map { AppItem(it.packageName, it.loadLabel(pm).toString()) }
            .sortedBy { it.label.lowercase() }
    }

    // ---- updates -------------------------------------------------------------------------

    /** Looks for a newer release; installs it right away if auto-update is on. */
    fun checkUpdates() {
        viewModelScope.launch {
            Updater.check(ctx)
            val s = Updater.state.value
            if (s is Updater.State.Available && autoUpdate.value) Updater.install(ctx, s)
        }
    }

    fun installUpdate(a: Updater.State.Available) {
        viewModelScope.launch { Updater.install(ctx, a) }
    }

    fun dismissUpdate() = Updater.dismiss()

    fun setLiveGrouped(on: Boolean) {
        Prefs.setLiveGrouped(ctx, on)
        liveGrouped.value = on
    }

    fun setAutoUpdate(on: Boolean) {
        Prefs.setAutoUpdateEnabled(ctx, on)
        autoUpdate.value = on
    }

    // ---- settings ------------------------------------------------------------------------

    fun setNflog(on: Boolean) {
        Prefs.setNflogEnabled(ctx, on)
        nflogOn.value = on
        viewModelScope.launch(Dispatchers.IO) {
            applyRules() // adds / removes the NFLOG rule
            Engine.restartReader()
        }
    }

    fun setCapture(on: Boolean) {
        Prefs.setCaptureHosts(ctx, on)
        captureOn.value = on
        viewModelScope.launch(Dispatchers.IO) {
            applyRules() // adds / removes the SNI and DNS rules
            Engine.restartReader()
        }
    }

    fun setStrict(on: Boolean) {
        Prefs.setStrictMode(ctx, on)
        strictOn.value = on
        viewModelScope.launch(Dispatchers.IO) { applyRules() }
    }

    val traffic = MutableStateFlow<List<Usage>>(emptyList())
    val trafficBusy = MutableStateFlow(false)

    /** days = 1 means since midnight; otherwise the last N days. */
    fun loadTraffic(days: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            trafficBusy.value = true
            val now = System.currentTimeMillis()
            val from = if (days <= 1) {
                java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
            } else now - days * 86_400_000L
            traffic.value = TrafficStats.query(ctx, from, now)
            trafficBusy.value = false
        }
    }

    fun setNotify(on: Boolean) {
        Prefs.setNotifyEnabled(ctx, on)
        notifyOn.value = on
        if (on) {
            // Apps already talking to the network are considered known; only new ones notify.
            val known = connections.value.mapNotNull { it.pkg } + log.value.mapNotNull { it.pkg }
            Prefs.seedKnown(ctx, known)
            MonitorService.start(ctx)
        } else {
            viewModelScope.launch(Dispatchers.IO) { syncService() }
        }
    }

    // ---- rules ---------------------------------------------------------------------------

    fun addRule(r: Rule) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.insert(r)
            applyRules()
        }
    }

    fun deleteRule(r: Rule) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.delete(r)
            applyRules()
        }
    }

    fun toggleRule(r: Rule) {
        viewModelScope.launch(Dispatchers.IO) {
            dao.update(r.copy(enabled = !r.enabled))
            applyRules()
        }
    }

    fun setAppBlocked(pkg: String, iface: String, blocked: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = dao.allOnce().filter { isAppRule(it, pkg, iface) }
            if (blocked && existing.isEmpty()) dao.insert(Rule(pkg = pkg, iface = iface, note = "app"))
            if (!blocked) existing.forEach { dao.delete(it) }
            applyRules()
        }
    }

    /** Strict mode: adds / removes the app from the whitelist. */
    fun setWhitelisted(pkg: String, allowed: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = dao.allOnce().filter { isWhitelistRule(it, pkg) }
            if (allowed && existing.isEmpty()) {
                dao.insert(Rule(pkg = pkg, action = "ALLOW", note = "whitelist"))
            }
            if (!allowed) existing.forEach { dao.delete(it) }
            applyRules()
        }
    }

    /**
     * mode 0: whole app; 1: app -> this destination; 2: any app -> this destination;
     * 3: app -> this domain; 4: any app -> this domain.
     */
    fun blockConn(c: Conn, mode: Int, durationMs: Long? = null) {
        if (mode != 2 && mode != 4 && c.pkg == null) return // never build an app rule without a package
        val dom = c.host?.let { IptablesEngine.normalizeDomain(it) }
        if ((mode == 3 || mode == 4) && dom == null) return
        val rule = when (mode) {
            0 -> Rule(pkg = c.pkg)
            1 -> Rule(pkg = c.pkg, proto = c.proto, ip = c.remoteIp, port = c.remotePort.toString())
            2 -> Rule(proto = c.proto, ip = c.remoteIp, port = c.remotePort.toString())
            3 -> Rule(pkg = c.pkg, domain = dom, note = "dominio")
            else -> Rule(domain = dom, note = "dominio")
        }
        addRule(rule.copy(expiresAt = durationMs?.let { System.currentTimeMillis() + it }))
    }

    /** Fresh domain resolution when a rule with a domain is added or re-applied. */
    private suspend fun applyRules() {
        status.value = Firewall.applyNow(ctx, freshResolve = true).message
        Engine.refreshCounters()
        syncService()
    }

    /** Screen-off rules need the process alive while the screen is off. */
    private suspend fun syncService() {
        val rules = dao.allOnce()
        if (Firewall.needsService(ctx, rules)) MonitorService.start(ctx)
        else if (!Prefs.notifyEnabled(ctx)) MonitorService.stop(ctx)
    }

    fun resetCounters() {
        viewModelScope.launch(Dispatchers.IO) {
            applyRules() // flushes the live counters into the saved ones...
            Prefs.resetRuleCounts(ctx) // ...which are then cleared
            Engine.refreshCounters()
        }
    }

    // ---- history -------------------------------------------------------------------------

    private val logDao = AppDatabase.get(ctx).log()

    suspend fun searchLog(q: String, from: Long, to: Long): List<LogRow> =
        logDao.search(q.trim(), from, to, 1000)

    fun clearLog() {
        viewModelScope.launch(Dispatchers.IO) {
            logDao.clear()
            status.value = "Historial borrado"
        }
    }

    fun exportCsv(rows: List<LogRow>) {
        viewModelScope.launch(Dispatchers.IO) {
            status.value = try {
                "Exportado en Descargas: " + CsvExport.save(ctx, rows)
            } catch (e: Exception) {
                "No se pudo exportar: ${e.message}"
            }
        }
    }

    fun panic() {
        viewModelScope.launch(Dispatchers.IO) { status.value = IptablesEngine.clear().message }
    }

    fun reapply() {
        viewModelScope.launch(Dispatchers.IO) { applyRules() }
    }

    fun installBoot() {
        viewModelScope.launch(Dispatchers.IO) {
            status.value = IptablesEngine.installBootModule(ctx).message
        }
    }
}
