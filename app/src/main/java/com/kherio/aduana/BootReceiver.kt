package com.kherio.aduana

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kherio.aduana.data.AppDatabase
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/**
 * After boot: re-applies the rules (so screen-off and domain rules are right from the start)
 * and restarts the background service when something needs it.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        thread {
            try {
                Engine.init(ctx)
                Thread.sleep(5000)
                if (!Shell.getShell().isRoot) return@thread
                runBlocking {
                    val rules = AppDatabase.get(ctx).rules().allOnce()
                    if (rules.isNotEmpty() || Prefs.strictMode(ctx)) Firewall.applyNow(ctx)
                    if (Firewall.needsService(ctx, rules)) MonitorService.start(ctx)
                }
            } catch (e: Exception) {
                // Nothing useful to do at boot if root is not available.
            } finally {
                pending.finish()
            }
        }
    }
}
