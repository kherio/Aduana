package com.kherio.aduana

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kherio.aduana.data.AppDatabase
import com.kherio.aduana.data.Rule
import com.kherio.aduana.data.isAppRule
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** Handles the Block / Allow buttons of the "new app" notification. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pkg = intent.getStringExtra(Notifier.EXTRA_PKG) ?: return
        ctx.getSystemService(NotificationManager::class.java).cancel(pkg.hashCode())

        // "Allow" only dismisses: connections are allowed by default and the app is already
        // marked as known, so it will not notify again.
        if (intent.action != Notifier.ACTION_BLOCK) return

        val pending = goAsync()
        thread {
            try {
                runBlocking {
                    val dao = AppDatabase.get(ctx).rules()
                    val exists = dao.allOnce().any { isAppRule(it, pkg, "ANY") }
                    if (!exists) dao.insert(Rule(pkg = pkg, note = "notificación"))
                    Firewall.applyNow(ctx)
                }
            } finally {
                pending.finish()
            }
        }
    }
}
