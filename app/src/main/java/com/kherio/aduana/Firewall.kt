package com.kherio.aduana

import android.content.Context
import android.os.PowerManager
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.data.Rule
import com.kherio.aduana.net.IptablesEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Single entry point that (re)builds the iptables rules from everything that influences them:
 * saved rules, settings (NFLOG, host capture, strict mode), screen state and domain -> IP data.
 */
object Firewall {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** domain -> (time, IPs) resolved through the system resolver. */
    private val resolved = ConcurrentHashMap<String, Pair<Long, List<String>>>()
    private const val RESOLVE_TTL_MS = 10 * 60 * 1000L

    private var pending: Job? = null

    fun screenOn(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java).isInteractive

    /** True when something needs the app to stay alive in the background. */
    fun needsService(ctx: Context, rules: List<Rule>): Boolean =
        Prefs.notifyEnabled(ctx) || rules.any { it.enabled && it.screenOffOnly }

    fun hasDomainRules(rules: List<Rule>) = rules.any { it.enabled && it.domain != null }

    suspend fun applyNow(ctx: Context, freshResolve: Boolean = false): IptablesEngine.ApplyResult {
        val app = ctx.applicationContext
        val rules = AppDatabase.get(app).rules().allOnce()
        resolveDomains(rules, freshResolve)
        return mutex.withLock {
            val o = IptablesEngine.Options(
                nflog = Prefs.nflogEnabled(app),
                captureHosts = Prefs.captureHosts(app),
                strict = Prefs.strictMode(app),
                screenOff = !screenOn(app),
                ownUid = app.applicationInfo.uid
            )
            IptablesEngine.apply(app, rules, o) { d -> domainIps(d) }
        }
    }

    /** Debounced apply for background triggers (new learned IPs, screen changes). */
    fun requestApply(ctx: Context, delayMs: Long = 1500) {
        val app = ctx.applicationContext
        synchronized(this) {
            pending?.cancel()
            pending = scope.launch {
                delay(delayMs)
                applyNow(app)
            }
        }
    }

    /** Learned IPs (SNI / DNS) plus freshly resolved ones for [domain]. */
    private fun domainIps(domain: String): List<String> =
        (Engine.ipsForDomain(domain) + (resolved[domain]?.second ?: emptyList())).distinct()

    private suspend fun resolveDomains(rules: List<Rule>, fresh: Boolean) {
        val now = System.currentTimeMillis()
        val todo = rules.asSequence()
            .filter { it.enabled && it.domain != null }
            .mapNotNull { IptablesEngine.normalizeDomain(it.domain!!) }
            .distinct()
            .filter {
                fresh || (resolved[it]?.first ?: 0L) + RESOLVE_TTL_MS < now
            }
            .toList()
        if (todo.isEmpty()) return
        coroutineScope {
            todo.map { d ->
                async {
                    // The system resolver has no timeout of its own: stop waiting after 4 s.
                    val job = async(Dispatchers.IO) {
                        try {
                            InetAddress.getAllByName(d).mapNotNull { it.hostAddress }
                        } catch (e: Exception) {
                            emptyList()
                        }
                    }
                    val ips = withTimeoutOrNull(4000) { job.await() } ?: emptyList()
                    resolved[d] = now to ips
                }
            }.awaitAll()
        }
    }
}
