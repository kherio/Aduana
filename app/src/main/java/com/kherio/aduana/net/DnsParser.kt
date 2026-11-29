package com.kherio.aduana.net

import java.net.InetAddress

/** Extracts (queried name, address) pairs from a raw IP/UDP packet carrying a DNS response. */
object DnsParser {
    fun parse(pkt: ByteArray): List<Pair<String, String>> {
        try {
            if (pkt.size < 28) return emptyList()
            val ver = (pkt[0].toInt() and 0xff) shr 4
            val ipHdr: Int
            val proto: Int
            if (ver == 4) {
                ipHdr = (pkt[0].toInt() and 0x0f) * 4
                proto = pkt[9].toInt() and 0xff
            } else if (ver == 6) {
                ipHdr = 40
                proto = pkt[6].toInt() and 0xff
            } else return emptyList()
            if (proto != 17) return emptyList()
            return parseDns(pkt, ipHdr + 8)
        } catch (e: Exception) {
            return emptyList() // truncated or malformed packet
        }
    }

    private fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)

    private fun parseDns(b: ByteArray, start: Int): List<Pair<String, String>> {
        if (b.size < start + 12) return emptyList()
        val flags = u16(b, start + 2)
        if (flags and 0x8000 == 0 || flags and 0x000f != 0) return emptyList() // not a NOERROR response
        val qd = u16(b, start + 4)
        val an = u16(b, start + 6)
        var p = start + 12
        var qname = ""
        for (i in 0 until qd) {
            val (n, np) = readName(b, p, start)
            if (i == 0) qname = n
            p = np + 4
        }
        if (qname.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until an) {
            val (_, np) = readName(b, p, start)
            p = np
            val type = u16(b, p)
            val rdlen = u16(b, p + 8)
            p += 10
            if (p + rdlen > b.size) break
            if ((type == 1 && rdlen == 4) || (type == 28 && rdlen == 16)) {
                val ip = InetAddress.getByAddress(b.copyOfRange(p, p + rdlen)).hostAddress
                if (ip != null) out.add(qname.lowercase() to ip)
            }
            p += rdlen
        }
        return out
    }

    /** Reads a (possibly compressed) name; returns it and the position after it in the record. */
    private fun readName(b: ByteArray, from: Int, dnsStart: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var p = from
        var end = -1
        var hops = 0
        while (true) {
            val len = b[p].toInt() and 0xff
            if (len == 0) {
                p++
                break
            }
            if (len and 0xc0 == 0xc0) {
                if (end < 0) end = p + 2
                p = dnsStart + (((len and 0x3f) shl 8) or (b[p + 1].toInt() and 0xff))
                if (++hops > 16) throw IllegalStateException("name loop")
                continue
            }
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(b, p + 1, len, Charsets.ISO_8859_1))
            p += 1 + len
        }
        return sb.toString() to (if (end >= 0) end else p)
    }
}
