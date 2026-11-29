package com.kherio.aduana

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.data.Rule
import com.kherio.aduana.data.isAppRule
import com.kherio.aduana.net.AppItem
import com.kherio.aduana.net.Conn
import com.kherio.aduana.net.IptablesEngine
import com.kherio.aduana.net.LogEntry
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

    val apps = MutableStateFlow<List<AppItem>>(emptyList())
    val status = MutableStateFlow<String?>(null)
    val nflogOn = MutableStateFlow(Prefs.nflogEnabled(ctx))
    val notifyOn = MutableStateFlow(Prefs.notifyEnabled(ctx))
    val autoUpdate = MutableStateFlow(Prefs.autoUpdateEnabled(ctx))
    val liveGrouped = MutableStateFlow(Prefs.liveGrouped(ctx))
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

    fun setNotify(on: Boolean) {
        Prefs.setNotifyEnabled(ctx, on)
        notifyOn.value = on
        if (on) {
            // Apps already talking to the network are considered known; only new ones notify.
            val known = connections.value.mapNotNull { it.pkg } + log.value.mapNotNull { it.pkg }
            Prefs.seedKnown(ctx, known)
            MonitorService.start(ctx)
        } else {
            MonitorService.stop(ctx)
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

    /** mode 0: whole app; 1: app -> this destination; 2: any app -> this destination. */
    fun blockConn(c: Conn, mode: Int) {
        if (mode != 2 && c.pkg == null) return // never build an app rule without a package
        val rule = when (mode) {
            0 -> Rule(pkg = c.pkg)
            1 -> Rule(pkg = c.pkg, proto = c.proto, ip = c.remoteIp, port = c.remotePort.toString())
            else -> Rule(proto = c.proto, ip = c.remoteIp, port = c.remotePort.toString())
        }
        addRule(rule)
    }

    private suspend fun applyRules() {
        status.value = IptablesEngine.apply(ctx, dao.allOnce(), Prefs.nflogEnabled(ctx)).message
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
