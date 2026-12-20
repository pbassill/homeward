package io.github.pbassill.homeward.guard.dns

import io.github.pbassill.homeward.core.net.DnsMessage
import java.io.ByteArrayOutputStream

/** Writes DNS packets for tests, independently of the code that reads them. */
internal object DnsPackets {
    class Rr(val type: Int, val ttl: Int, val data: ByteArray, val name: String? = null)

    fun query(name: String, type: Int = DnsMessage.TYPE_A, id: Int = 0x1234, udpSize: Int? = null): ByteArray =
        packet(id, 0x0100, name, type, additional = udpSize?.let { listOf(Rr(DnsWire.TYPE_OPT, 0, ByteArray(0), "")) }.orEmpty(), optSize = udpSize)

    fun answer(query: ByteArray, name: String, records: List<Rr>, rcode: Int = 0, authority: List<Rr> = emptyList(), type: Int = DnsMessage.TYPE_A): ByteArray {
        val id = (query[0].toInt() and 0xff shl 8) or (query[1].toInt() and 0xff)
        return packet(id, 0x8180 or rcode, name, type, records, authority)
    }

    fun address(last: Int, ttl: Int = 300) = Rr(DnsMessage.TYPE_A, ttl, byteArrayOf(192.toByte(), 0, 2, last.toByte()))

    /** [minimum] is how long "no such name" may be believed. */
    fun soa(ttl: Int, minimum: Int) = Rr(
        DnsWire.TYPE_SOA,
        ttl,
        byteArrayOf(0, 0) + ByteArray(16) + byteArrayOf((minimum ushr 24).toByte(), (minimum ushr 16).toByte(), (minimum ushr 8).toByte(), minimum.toByte()),
    )

    private fun packet(
        id: Int,
        flags: Int,
        name: String,
        type: Int,
        answers: List<Rr> = emptyList(),
        authority: List<Rr> = emptyList(),
        additional: List<Rr> = emptyList(),
        optSize: Int? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write(value ushr 8)
            out.write(value)
        }
        listOf(id, flags, 1, answers.size, authority.size, additional.size).forEach(::u16)
        out.write(encode(name))
        u16(type)
        u16(1)
        for (record in answers + authority + additional) {
            if (record.name == null) u16(0xc00c) else out.write(encode(record.name))
            u16(record.type)
            u16(if (record.type == DnsWire.TYPE_OPT) checkNotNull(optSize) else 1)
            u16(record.ttl ushr 16)
            u16(record.ttl)
            u16(record.data.size)
            out.write(record.data)
        }
        return out.toByteArray()
    }

    private fun encode(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        name.split('.').filter { it.isNotEmpty() }.forEach {
            out.write(it.length)
            out.write(it.toByteArray())
        }
        out.write(0)
        return out.toByteArray()
    }
}
