package com.kherio.aduana.net

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Process
import com.kherio.aduana.Engine
import com.topjohnwu.superuser.Shell

data class Usage(
    val uid: Int,
    val pkg: String?,
    val label: String,
    val wifiRx: Long,
    val wifiTx: Long,
    val mobRx: Long,
    val mobTx: Long
) {
    val total: Long get() = wifiRx + wifiTx + mobRx + mobTx
    val rx: Long get() = wifiRx + mobRx
    val tx: Long get() = wifiTx + mobTx
}

/** Per-app data usage from the system's NetworkStats (needs the usage-access app op). */
object TrafficStats {
    fun hasPermission(ctx: Context): Boolean {
        val ops = ctx.getSystemService(AppOpsManager::class.java)
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** Grants usage access through root, no settings screen needed. */
    fun grant(ctx: Context) {
        Shell.cmd("appops set ${ctx.packageName} GET_USAGE_STATS allow").exec()
    }

    fun query(ctx: Context, from: Long, to: Long): List<Usage> {
        if (!hasPermission(ctx)) grant(ctx)
        val nsm = ctx.getSystemService(NetworkStatsManager::class.java)
        val acc = HashMap<Int, LongArray>() // uid -> [wifiRx, wifiTx, mobRx, mobTx]

        fun collect(type: Int, offset: Int) {
            try {
                val stats = nsm.querySummary(type, null, from, to)
                val b = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(b)
                    val a = acc.getOrPut(b.uid) { LongArray(4) }
                    a[offset] += b.rxBytes
                    a[offset + 1] += b.txBytes
                }
                stats.close()
            } catch (e: Exception) {
                // permission missing or no data for this network type
            }
        }
        collect(ConnectivityManager.TYPE_WIFI, 0)
        collect(ConnectivityManager.TYPE_MOBILE, 2)

        return acc.map { (uid, a) ->
            val (pkg, label) = Engine.appFor(uid)
            Usage(uid, pkg, label, a[0], a[1], a[2], a[3])
        }.filter { it.total > 0 }.sortedByDescending { it.total }
    }
}
