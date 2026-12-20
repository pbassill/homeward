package io.github.pbassill.homeward.core.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DnsMessageTest {
    private fun name(vararg labels: String) =
        labels.fold(ByteArray(0)) { out, label -> out + label.length.toByte() + label.toByteArray() } + 0

    private fun query(name: ByteArray = name("www", "Example", "org"), type: Int = 1, flags: Int = 0x0100, questions: Int = 1) =
        byteArrayOf(0x12, 0x34, (flags shr 8).toByte(), flags.toByte(), 0, questions.toByte(), 0, 0, 0, 0, 0, 0) +
            name + byteArrayOf(0, type.toByte(), 0, 1)

    @Test
    fun `reads an ordinary query`() {
        val parsed = checkNotNull(DnsMessage.parseQuery(query(type = 28)))
        assertEquals(0x1234, parsed.id)
        assertEquals("www.example.org", parsed.name)
        assertEquals(DnsMessage.TYPE_AAAA, parsed.type)
        assertEquals("the name stays out of logs", "DnsQuery(type=28)", parsed.toString())
    }

    @Test
    fun `extra records after the question are fine`() {
        val edns = byteArrayOf(0, 0, 41, 4, -48, 0, 0, 0, 0, 0, 0)
        assertNotNull(DnsMessage.parseQuery(query().also { it[11] = 1 } + edns))
    }

    @Test
    fun `answers carry the address and match the question`() {
        val query = checkNotNull(DnsMessage.parseQuery(query()))
        val reply = DnsMessage.answer(query, listOf(byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6, 7, 8)), ttlSeconds = 70_000)
        val parsed = checkNotNull(DnsMessage.parseResponse(reply))
        assertTrue(DnsMessage.isAnswerTo(query, reply))
        assertEquals(DnsMessage.RCODE_OK, parsed.rcode)
        assertEquals(listOf(70_000L, 70_000L), parsed.answers.map { it.ttl })
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), parsed.answers[1].data)
        assertThrows(IllegalArgumentException::class.java) { DnsMessage.answer(query, listOf(ByteArray(16)), 1) }
    }

    @Test
    fun `refusals are valid empty replies`() {
        val query = checkNotNull(DnsMessage.parseQuery(query()))
        for (code in listOf(DnsMessage.RCODE_REFUSED, DnsMessage.RCODE_NXDOMAIN, DnsMessage.RCODE_SERVFAIL)) {
            val parsed = checkNotNull(DnsMessage.parseResponse(DnsMessage.refuse(query, code)))
            assertEquals(code, parsed.rcode)
            assertTrue(parsed.answers.isEmpty())
        }
    }

    @Test
    fun `replies to something else are noticed`() {
        val query = checkNotNull(DnsMessage.parseQuery(query()))
        val reply = DnsMessage.refuse(query)
        assertFalse(DnsMessage.isAnswerTo(query, DnsMessage.withId(reply, 1)))
        val other = checkNotNull(DnsMessage.parseQuery(query(name("evil", "example"))))
        assertFalse(DnsMessage.isAnswerTo(query, DnsMessage.refuse(other)))
        assertFalse(DnsMessage.isAnswerTo(query, query()))
    }

    @Test
    fun `malformed queries are refused`() {
        val good = query()
        val bad = mapOf(
            "a response" to query(flags = 0x8100),
            "another opcode" to query(flags = 0x2800),
            "no question" to query(questions = 0),
            "two questions" to query(questions = 2),
            "long label" to query(byteArrayOf(64) + ByteArray(64) { 97 } + 0),
            "long name" to query(name(*Array(5) { "a".repeat(60) })),
            "dot in a label" to query(name("bad.example", "org")),
            "control byte in a label" to query(name("a\u0000b", "org")),
            "points at itself" to query(byteArrayOf(0xc0.toByte(), 12)),
            "points past the end" to query(byteArrayOf(0xff.toByte(), 0xff.toByte())),
        )
        bad.forEach { (name, packet) -> assertNull(name, DnsMessage.parseQuery(packet)) }
        for (length in 0 until good.size) assertNull("cut to $length", DnsMessage.parseQuery(good.copyOf(length)))
    }

    @Test
    fun `random bytes never throw`() {
        val random = Random(1)
        val base = DnsMessage.answer(checkNotNull(DnsMessage.parseQuery(query())), listOf(ByteArray(4)), 5)
        repeat(50_000) {
            val packet = if (it % 2 == 0) random.nextBytes(random.nextInt(80)) else base.copyOf().also { p -> p[random.nextInt(p.size)] = random.nextInt().toByte() }
            DnsMessage.parseQuery(packet)
            DnsMessage.parseResponse(packet)
            UdpPacket.parse(packet)
        }
    }
}
