package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.core.net.DnsMessage
import io.github.pbassill.homeward.guard.vpn.i32
import io.github.pbassill.homeward.guard.vpn.putI32
import io.github.pbassill.homeward.guard.vpn.putU16
import io.github.pbassill.homeward.guard.vpn.u16
import io.github.pbassill.homeward.guard.vpn.u8

/** The parts of a raw DNS packet that forwarding and caching need. Returns null, and never throws, for malformed ones. */
internal object DnsWire {
    const val TYPE_SOA = 6
    const val TYPE_OPT = 41
    const val TYPE_SVCB = 64
    const val TYPE_ANY = 255
    private const val HEADER = 12
    private const val FLAG_TRUNCATED = 0x0200
    private const val PLAIN_UDP_LIMIT = 512

    /** One record. [ttlAt] is where its time to live is, and [data] is where its contents are. */
    class Record(val section: Int, val type: Int, val udpSize: Int, val ttlAt: Int, val data: IntRange)

    /** Where the question ends. A question has no reason to use compression, so that is refused. */
    fun questionEnd(packet: ByteArray): Int? {
        if (packet.size < HEADER) return null
        var at = HEADER
        while (true) {
            if (at >= packet.size) return null
            val length = packet.u8(at)
            if (length and 0xc0 != 0) return null
            at += 1 + length
            if (length == 0) return (at + 4).takeIf { it <= packet.size }
        }
    }

    /** Every record after the question, or null if any part of the packet does not add up. */
    fun records(packet: ByteArray): List<Record>? {
        var at = questionEnd(packet) ?: return null
        if (packet.u16(4) != 1) return null
        val found = ArrayList<Record>()
        for (section in 0..2) {
            repeat(packet.u16(6 + section * 2)) {
                at = nameEnd(packet, at) ?: return null
                if (at + 10 > packet.size) return null
                val start = at + 10
                val end = start + packet.u16(at + 8)
                if (end > packet.size) return null
                found += Record(section, packet.u16(at), packet.u16(at + 2), at + 4, start until end)
                at = end
            }
        }
        return found
    }

    /** The largest answer the app will take over UDP. */
    fun udpLimit(query: ByteArray): Int =
        records(query)?.firstOrNull { it.type == TYPE_OPT }?.udpSize?.coerceAtLeast(PLAIN_UDP_LIMIT) ?: PLAIN_UDP_LIMIT

    /** The same for every query that would get the same answer, whatever its id and letter case. */
    fun cacheKey(query: ByteArray): String? {
        val end = questionEnd(query) ?: return null
        val same = query.copyOf()
        same.putU16(0, 0)
        for (at in HEADER until end - 4) same[at] = lowerCase(same[at])
        return String(same, Charsets.ISO_8859_1)
    }

    /** [answer] as the reply to [query]: with its id, and its question spelt as the app spelt it. Null if it answers another question. */
    fun addressedTo(query: ByteArray, answer: ByteArray): ByteArray? {
        val end = questionEnd(query) ?: return null
        if (questionEnd(answer) != end) return null
        if ((HEADER until end).any { lowerCase(query[it]) != lowerCase(answer[it]) }) return null
        val out = answer.copyOf()
        query.copyInto(out, 0, 0, 2)
        query.copyInto(out, HEADER, HEADER, end)
        return out
    }

    /** Only the question, marked as cut short, so that the app asks again over TCP. */
    fun truncated(answer: ByteArray): ByteArray? {
        val end = questionEnd(answer) ?: return null
        val out = answer.copyOf(end)
        out.putU16(2, out.u16(2) or FLAG_TRUNCATED)
        for (count in 6..10 step 2) out.putU16(count, 0)
        return out
    }

    /**
     * For how long [answer] may be reused, or 0 if it may not. "No such name" counts only if the answer
     * says for how long, as RFC 2308 requires.
     */
    fun lifetimeSeconds(answer: ByteArray): Long {
        val flags = if (answer.size >= HEADER) answer.u16(2) else return 0
        val rcode = flags and 0xf
        if (flags and FLAG_TRUNCATED != 0 || (rcode != DnsMessage.RCODE_OK && rcode != DnsMessage.RCODE_NXDOMAIN)) return 0
        val records = records(answer)?.filter { it.type != TYPE_OPT } ?: return 0
        val answers = records.filter { it.section == 0 }
        val limit = if (rcode == DnsMessage.RCODE_OK && answers.isNotEmpty()) {
            answers.minOf { ttl(answer, it) }
        } else {
            val soa = records.firstOrNull { it.section == 1 && it.type == TYPE_SOA } ?: return 0
            if (soa.data.count() < 4) return 0
            minOf(ttl(answer, soa), seconds(answer.i32(soa.data.last - 3)), MAX_NEGATIVE_SECONDS)
        }
        return minOf(limit, MAX_SECONDS)
    }

    /** A copy of [answer] in which every record has [seconds] less to live. */
    fun aged(answer: ByteArray, seconds: Long): ByteArray {
        val out = answer.copyOf()
        for (record in records(answer).orEmpty()) {
            if (record.type != TYPE_OPT) out.putI32(record.ttlAt, (ttl(answer, record) - seconds).coerceAtLeast(0).toInt())
        }
        return out
    }

    private fun lowerCase(byte: Byte): Byte = if (byte in 'A'.code..'Z'.code) (byte + 32).toByte() else byte

    private fun ttl(packet: ByteArray, record: Record): Long = seconds(packet.i32(record.ttlAt))

    /** A time with its top bit set means zero (RFC 2181). */
    private fun seconds(value: Int): Long = if (value < 0) 0 else value.toLong()

    private fun nameEnd(packet: ByteArray, from: Int): Int? {
        var at = from
        while (at < packet.size) {
            val length = packet.u8(at)
            when {
                length == 0 -> return at + 1
                length and 0xc0 == 0xc0 -> return (at + 2).takeIf { it <= packet.size }
                length and 0xc0 != 0 -> return null
                else -> at += 1 + length
            }
        }
        return null
    }

    private const val MAX_SECONDS = 3_600L
    private const val MAX_NEGATIVE_SECONDS = 300L
}
