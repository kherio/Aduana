package com.kherio.aduana.net

data class Conn(
    val proto: String,
    val uid: Int,
    val pkg: String?,
    val label: String,
    val remoteIp: String,
    val remotePort: Int,
    val state: String
) {
    val key: String get() = "$proto|$uid|$remoteIp|$remotePort"

    /** "1.2.3.4:443" or "[2001:db8::1]:443". */
    fun remote(): String =
        if (':' in remoteIp) "[$remoteIp]:$remotePort" else "$remoteIp:$remotePort"
}

data class LogEntry(
    val time: Long,
    val label: String,
    val pkg: String?,
    val proto: String,
    val remote: String,
    val ip: String = ""
)

data class AppItem(val pkg: String, val label: String)
