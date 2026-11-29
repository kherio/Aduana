package com.kherio.aduana.net

data class Conn(
    val proto: String,
    val uid: Int,
    val pkg: String?,
    val label: String,
    val remoteIp: String,
    val remotePort: Int,
    val state: String,
    /** Host name learned from SNI / DNS captures, if any. */
    val host: String? = null
) {
    val key: String get() = "$proto|$uid|$remoteIp|$remotePort"

    /** "1.2.3.4:443" or "[2001:db8::1]:443". */
    fun remote(): String =
        if (':' in remoteIp) "[$remoteIp]:$remotePort" else "$remoteIp:$remotePort"

    /** Host name when known, otherwise the IP, plus the port. */
    fun display(): String = if (host != null) "$host:$remotePort" else remote()
}

data class LogEntry(
    val time: Long,
    val label: String,
    val pkg: String?,
    val proto: String,
    val remote: String
)

/** A socket an app has open and is waiting on (TCP LISTEN or an unconnected UDP socket). */
data class Listener(
    val proto: String,
    val uid: Int,
    val pkg: String?,
    val label: String,
    val localIp: String,
    val localPort: Int,
    /** False when bound to loopback only (not reachable from the network). */
    val exposed: Boolean
)

data class AppItem(val pkg: String, val label: String)
