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
