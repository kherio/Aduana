package com.kherio.aduana

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.kherio.aduana.net.Conn

object Notifier {
    const val CHANNEL_NEW = "new_apps"
    const val CHANNEL_SERVICE = "service"

    const val ACTION_BLOCK = "com.kherio.aduana.BLOCK"
    const val ACTION_ALLOW = "com.kherio.aduana.ALLOW"
    const val EXTRA_PKG = "pkg"

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_NEW, "Apps nuevas conectando", NotificationManager.IMPORTANCE_DEFAULT)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, "Vigilancia en segundo plano", NotificationManager.IMPORTANCE_MIN)
        )
    }

    fun openAppIntent(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun actionIntent(ctx: Context, action: String, pkg: String): PendingIntent {
        val i = Intent(ctx, ActionReceiver::class.java)
            .setAction(action)
            .putExtra(EXTRA_PKG, pkg)
        return PendingIntent.getBroadcast(
            ctx, (action + pkg).hashCode(), i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** "This app is connecting for the first time" with Block / Allow buttons. */
    @Suppress("DEPRECATION")
    fun newApp(ctx: Context, c: Conn) {
        val pkg = c.pkg ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannels(ctx)

        val n = Notification.Builder(ctx, CHANNEL_NEW)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("${c.label} se conecta por primera vez")
            .setContentText("${c.proto} → ${c.remote()}")
            .setContentIntent(openAppIntent(ctx))
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(0, "Bloquear", actionIntent(ctx, ACTION_BLOCK, pkg)).build()
            )
            .addAction(
                Notification.Action.Builder(0, "Permitir", actionIntent(ctx, ACTION_ALLOW, pkg)).build()
            )
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify(pkg.hashCode(), n)
    }
}
