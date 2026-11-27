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
import com.kherio.aduana.net.ConnectionMonitor
import com.kherio.aduana.net.IptablesEngine
import com.kherio.aduana.net.LogEntry
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val dao = AppDatabase.get(ctx).rules()
    private val monitor = ConnectionMonitor(ctx)

    val rules: StateFlow<List<Rule>> =
        dao.all().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val connections = MutableStateFlow<List<Conn>>(emptyList())
    val log = MutableStateFlow<List<LogEntry>>(emptyList())
    val apps = MutableStateFlow<List<AppItem>>(emptyList())
    val rootOk = MutableStateFlow<Boolean?>(null)
    val status = MutableStateFlow<String?>(null)

    private val seen = HashSet<String>()
    private var job: Job? = null

    /** Called from onStart: polls the socket tables every 2 s while the UI is visible. */
    fun start() {
        if (job?.isActive == true) return
        job = viewModelScope.launch(Dispatchers.IO) {
            rootOk.value = Shell.getShell().isRoot
            if (apps.value.isEmpty()) loadApps()
            while (isActive) {
                if (rootOk.value == true) refresh()
                delay(2000)
            }
        }
    }

    /** Called from onStop. */
    fun stop() {
        job?.cancel()
    }

    fun clearStatus() {
        status.value = null
    }

    private fun refresh() {
        val snap = monitor.snapshot()
        connections.value = snap
        val fresh = snap.filter { seen.add(it.key) }
        if (fresh.isNotEmpty()) {
            val now = System.currentTimeMillis()
            log.value = (fresh.map { LogEntry(now, it.label, it.pkg, it.proto, it.remote()) } + log.value)
                .take(500)
        }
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
        status.value = IptablesEngine.apply(ctx, dao.allOnce()).message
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
