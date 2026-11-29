package com.kherio.aduana.net

import java.net.InetAddress

/**
 * IP -> domain names learned by sniffing DNS responses (see [DnsParser]). Bounded LRU;
 * the newest answer for an IP wins, which is what the user wants to see for CDN addresses.
 */
object DomainCache {
    private const val MAX = 6000

    private val ipToName = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX
    }

    /** Patterns of enabled domain rules, so a new answer for one of them triggers a re-apply. */
    @Volatile
    var watched: List<String> = emptyList()

    /** Canonical text of an IP literal (Java and iptables formats of IPv6 differ). */
    fun norm(ip: String): String {
        val clean = ip.substringBefore('%')
        if (':' !in clean) return clean
        return try {
            InetAddress.getByName(clean).hostAddress ?: clean // literal: no DNS lookup happens
        } catch (e: Exception) {
            clean
        }
    }

    /** Returns true if this changed what we know about [ip]. */
    @Synchronized
    fun put(name: String, ip: String): Boolean {
        val k = norm(ip)
        return ipToName.put(k, name) != name
    }

    @Synchronized
    fun nameFor(ip: String): String? = ipToName[norm(ip)]

    /** Known IPs whose name is [pattern] or a subdomain of it ("*.x.com" is the same as "x.com"). */
    @Synchronized
    fun ipsFor(pattern: String): Set<String> {
        val out = HashSet<String>()
        for ((ip, name) in ipToName) if (matches(pattern, name)) out.add(ip)
        return out
    }

    fun matches(pattern: String, name: String): Boolean {
        val base = pattern.removePrefix("*.").lowercase()
        val n = name.lowercase()
        return n == base || n.endsWith(".$base")
    }

    fun isWatched(name: String): Boolean = watched.any { matches(it, name) }
}
