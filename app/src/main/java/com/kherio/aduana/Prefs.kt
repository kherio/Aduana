package com.kherio.aduana

import android.content.Context

/** Tiny SharedPreferences wrapper for the app settings. */
object Prefs {
    private fun sp(c: Context) =
        c.applicationContext.getSharedPreferences("aduana", Context.MODE_PRIVATE)

    fun nflogEnabled(c: Context): Boolean = sp(c).getBoolean("nflog", true)
    fun setNflogEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("nflog", v).apply()

    fun notifyEnabled(c: Context): Boolean = sp(c).getBoolean("notify", false)
    fun setNotifyEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("notify", v).apply()

    fun liveGrouped(c: Context): Boolean = sp(c).getBoolean("live_grouped", true)
    fun setLiveGrouped(c: Context, v: Boolean) = sp(c).edit().putBoolean("live_grouped", v).apply()

    fun autoUpdateEnabled(c: Context): Boolean = sp(c).getBoolean("auto_update", true)
    fun setAutoUpdateEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("auto_update", v).apply()

    fun captureHosts(c: Context): Boolean = sp(c).getBoolean("capture_hosts", true)
    fun setCaptureHosts(c: Context, v: Boolean) = sp(c).edit().putBoolean("capture_hosts", v).apply()

    fun strictMode(c: Context): Boolean = sp(c).getBoolean("strict", false)
    fun setStrictMode(c: Context, v: Boolean) = sp(c).edit().putBoolean("strict", v).apply()

    /** History retention in days. */
    fun retentionDays(c: Context): Int = sp(c).getInt("retention_days", 30)

    /** Accumulated packet counters per rule id ("id=count;id=count"). */
    @Synchronized
    fun ruleCounts(c: Context): Map<Long, Long> =
        (sp(c).getString("rule_counts", "") ?: "").split(';').mapNotNull {
            val x = it.split('=')
            val k = x.getOrNull(0)?.toLongOrNull()
            val v = x.getOrNull(1)?.toLongOrNull()
            if (k != null && v != null) k to v else null
        }.toMap()

    @Synchronized
    fun addRuleCounts(c: Context, add: Map<Long, Long>) {
        val m = HashMap(ruleCounts(c))
        for ((k, v) in add) m.merge(k, v, Long::plus)
        sp(c).edit().putString("rule_counts", m.entries.joinToString(";") { "${it.key}=${it.value}" }).apply()
    }

    @Synchronized
    fun resetRuleCounts(c: Context) = sp(c).edit().remove("rule_counts").apply()

    fun lastUpdateCheck(c: Context): Long = sp(c).getLong("last_update_check", 0L)
    fun setLastUpdateCheck(c: Context, t: Long) = sp(c).edit().putLong("last_update_check", t).apply()

    private fun known(c: Context): Set<String> = sp(c).getStringSet("known", emptySet()) ?: emptySet()

    /** Marks [pkg] as already seen. Returns true if it was new. */
    @Synchronized
    fun markKnown(c: Context, pkg: String): Boolean {
        val s = HashSet(known(c))
        val added = s.add(pkg)
        if (added) sp(c).edit().putStringSet("known", s).apply()
        return added
    }

    /** Apps that were already talking to the network when notifications were enabled. */
    @Synchronized
    fun seedKnown(c: Context, pkgs: Collection<String>) {
        val s = HashSet(known(c))
        if (s.addAll(pkgs)) sp(c).edit().putStringSet("known", s).apply()
    }
}
