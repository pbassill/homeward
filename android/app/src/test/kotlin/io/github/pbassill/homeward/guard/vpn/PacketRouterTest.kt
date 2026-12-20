package io.github.pbassill.homeward.guard.vpn

import io.github.pbassill.homeward.core.net.UdpPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import kotlin.random.Random

private const val MTU = 1_500
private const val APP_PORT = 40_000

class PacketRouterTest {
    private val v4App = InetAddress.getByName("198.18.53.1").address
    private val v4Dns = InetAddress.getByName("198.18.53.2").address
    private val v6App = InetAddress.getByName("fd53:686f:6d65:7764::1").address
    private val v6Dns = InetAddress.getByName("fd53:686f:6d65:7764::2").address
    private val families = listOf(v4App to v4Dns, v6App to v6Dns)

    private val sent = ArrayList<ByteArray>()
    private val asked = ArrayList<ByteArray>()
    private var now = 0L
    private var answer: (ByteArray) -> ByteArray? = { it.reversedArray() }
    private val router = PacketRouter(
        { query, _, reply ->
            asked += query
            reply(answer(query))
        },
        MTU,
        { now },
        sent::add,
    )

    private fun send(packet: ByteArray) = router.receive(packet, packet.size)

    private val question = ByteArray(40) { it.toByte() }

    private fun tcp(app: ByteArray, dns: ByteArray, seq: Int, ack: Int, flags: Int, payload: ByteArray = ByteArray(0), port: Int = 53, window: Int = 65_535, mss: Int? = null) =
        TcpSegment(app, APP_PORT, dns, port, seq, ack, flags, window, payload, mss).encode()

    private fun lastTcp() = checkNotNull(TcpSegment.parse(checkNotNull(IpPacket.parse(sent.last()))))

    private fun allTcp() = sent.map { checkNotNull(TcpSegment.parse(checkNotNull(IpPacket.parse(it)))) }

    private fun framed(message: ByteArray) = ByteArray(2).also { it.putU16(0, message.size) } + message

    /** Shakes hands and returns the server's first sequence number. */
    private fun connect(app: ByteArray, dns: ByteArray, seq: Int = 1_000, window: Int = 65_535, mss: Int? = 1_400): Int {
        send(tcp(app, dns, seq, 0, TcpSegment.SYN, window = window, mss = mss))
        val hello = lastTcp()
        assertEquals(TcpSegment.SYN or TcpSegment.ACK, hello.flags)
        assertEquals(seq + 1, hello.ack)
        send(tcp(app, dns, seq + 1, hello.seq + 1, TcpSegment.ACK, window = window))
        return hello.seq
    }

    @Test
    fun `DNS over UDP is answered on both address families`() {
        for ((app, dns) in families) {
            send(UdpPacket(app, APP_PORT, dns, 53, question).encode())
            val reply = checkNotNull(UdpPacket.parse(sent.last()))
            assertArrayEquals(dns, reply.source)
            assertArrayEquals(app, reply.destination)
            assertEquals(53 to APP_PORT, reply.sourcePort to reply.destinationPort)
            assertArrayEquals(question.reversedArray(), reply.payload)
        }
    }

    @Test
    fun `everything that is not for our DNS address is dropped without an answer`() {
        val elsewhere = listOf(byteArrayOf(8, 8, 8, 8) to v4App, InetAddress.getByName("2001:4860:4860::8888").address to v6App)
        for ((target, app) in elsewhere) {
            send(UdpPacket(app, APP_PORT, target, 53, question).encode())
            send(UdpPacket(app, APP_PORT, target, 443, question).encode())
            send(tcp(app, target, 1, 0, TcpSegment.SYN, port = 443))
        }
        send(UdpPacket(v4App, APP_PORT, v4Dns, 853, question).encode())
        send(IpPacket(1, v4App, v4Dns, ByteArray(8)).encode())
        assertTrue(sent.isEmpty())
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `encrypted DNS to our address is refused at once`() {
        for ((app, dns) in families) {
            send(tcp(app, dns, 77, 0, TcpSegment.SYN, port = 853))
            val reply = lastTcp()
            assertTrue(reply.isRst)
            assertEquals(78, reply.ack)
        }
    }

    @Test
    fun `a question over TCP is answered and the connection closes cleanly`() {
        for ((app, dns) in families) {
            sent.clear()
            val start = connect(app, dns)
            val ask = framed(question)
            send(tcp(app, dns, 1_001, start + 1, TcpSegment.ACK or TcpSegment.PSH, ask))
            val reply = lastTcp()
            assertArrayEquals(framed(question.reversedArray()), reply.payload)
            assertEquals(1_001 + ask.size, reply.ack)
            val end = reply.seq + reply.payload.size
            send(tcp(app, dns, 1_001 + ask.size, end, TcpSegment.FIN or TcpSegment.ACK))
            assertTrue(lastTcp().isFin)
            send(tcp(app, dns, 1_002 + ask.size, end + 1, TcpSegment.ACK))
            assertEquals(false, router.needsTimer)
            assertTrue(allTcp().none { it.isRst })
        }
    }

    @Test
    fun `a question may arrive in pieces, twice, or out of order`() {
        val start = connect(v4App, v4Dns)
        val ask = framed(question)
        fun piece(from: Int, to: Int) =
            send(tcp(v4App, v4Dns, 1_001 + from, start + 1, TcpSegment.ACK, ask.copyOfRange(from, to)))
        piece(0, 1)
        piece(10, ask.size) // too early: asked for again, not used
        assertEquals(1_002, lastTcp().ack)
        piece(0, 10) // overlaps what is already here
        assertTrue(asked.isEmpty())
        piece(10, ask.size)
        piece(10, ask.size) // sent again
        assertEquals(1, asked.size)
        assertArrayEquals(question, asked.single())
    }

    @Test
    fun `a long answer fits the window and the segment size, and what is lost is sent again`() {
        val long = Random(1).nextBytes(20_000)
        answer = { long }
        val start = connect(v4App, v4Dns, window = 3_000, mss = 1_000)
        send(tcp(v4App, v4Dns, 1_001, start + 1, TcpSegment.ACK, framed(question), window = 3_000))
        val got = ByteArray(long.size + 2)
        var have = 0
        var rounds = 0
        var lose = true
        while (have < got.size) {
            check(rounds++ < 1_000) { "no progress" }
            val data = allTcp().filter { it.payload.isNotEmpty() }
            assertTrue(data.sumOf { it.payload.size } <= 3_000)
            sent.clear()
            for (segment in data) {
                assertTrue(segment.payload.size <= 1_000)
                val at = segment.seq - start - 1
                // Drops one segment in the middle, so that the server has to send it again.
                if (lose && at >= 5_000) {
                    lose = false
                    break
                }
                if (at == have) {
                    segment.payload.copyInto(got, at)
                    have += segment.payload.size
                }
            }
            now += 1_100
            send(tcp(v4App, v4Dns, 1_001 + question.size + 2, start + 1 + have, TcpSegment.ACK, window = 3_000))
            router.tick()
        }
        assertArrayEquals(framed(long), got)
    }

    @Test
    fun `sequence numbers may wrap round`() {
        val start = connect(v4App, v4Dns, seq = -3)
        send(tcp(v4App, v4Dns, -2, start + 1, TcpSegment.ACK, framed(question)))
        assertArrayEquals(question, asked.single())
        assertEquals(-2 + question.size + 2, lastTcp().ack)
    }

    @Test
    fun `TCP that is not DNS, and segments from nowhere, are refused`() {
        val start = connect(v4App, v4Dns)
        send(tcp(v4App, v4Dns, 1_001, start + 1, TcpSegment.ACK, byteArrayOf(0, 1, 9)))
        assertTrue(lastTcp().isRst)
        send(tcp(v4App, v4Dns, 5, 6, TcpSegment.ACK, byteArrayOf(1)))
        assertTrue(lastTcp().isRst)
        assertEquals(6, lastTcp().seq)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `connections are limited and forgotten`() {
        val replies = ArrayList<ByteArray>()
        val server = DnsTcpServer({ _, _, _ -> }, { now }, MTU, replies::add)
        for (port in 1..500) {
            now++
            server.receive(TcpSegment(v4App, port, v4Dns, 53, 1, 0, TcpSegment.SYN))
            assertTrue(server.open <= 64)
        }
        assertEquals(64, server.open)
        now += 31_000
        server.tick()
        assertEquals(0, server.open)
    }

    @Test
    fun `whatever arrives, nothing breaks`() {
        val random = Random(20_261_220)
        val good = families.flatMap { (app, dns) ->
            listOf(
                UdpPacket(app, APP_PORT, dns, 53, question).encode(),
                tcp(app, dns, 1, 0, TcpSegment.SYN, mss = 1_000),
                tcp(app, dns, 2, 1, TcpSegment.ACK, framed(question)),
                tcp(app, dns, 2, 1, TcpSegment.FIN or TcpSegment.ACK),
            )
        }
        for (packet in good) {
            for (length in 0..packet.size) router.receive(packet, length)
            for (length in 0..packet.size) send(packet.copyOf(length))
        }
        repeat(100_000) {
            val packet = good[random.nextInt(good.size)].copyOf()
            repeat(random.nextInt(1, 6)) { packet[random.nextInt(packet.size)] = random.nextInt().toByte() }
            send(packet)
            if (it % 100 == 0) {
                now += 500
                router.tick()
                sent.clear()
            }
        }
        repeat(50_000) {
            send(random.nextBytes(random.nextInt(0, 120)))
            send(byteArrayOf(0x45) + random.nextBytes(random.nextInt(0, 80)))
            send(byteArrayOf(0x60) + random.nextBytes(random.nextInt(0, 80)))
        }
        // It still works afterwards.
        sent.clear()
        send(UdpPacket(v4App, APP_PORT, v4Dns, 53, question).encode())
        assertNotNull(UdpPacket.parse(sent.single()))
    }

    @Test
    fun `packets survive a round trip and fragments do not`() {
        for ((app, dns) in families) {
            val segment = TcpSegment(app, 1, dns, 2, -5, 7, TcpSegment.ACK, 99, byteArrayOf(1, 2, 3), 1_234)
            val bytes = segment.encode()
            val back = checkNotNull(TcpSegment.parse(checkNotNull(IpPacket.parse(bytes))))
            assertEquals(listOf(1, 2, -5, 7, TcpSegment.ACK, 99, 1_234), back.run { listOf(sourcePort, destinationPort, seq, ack, flags, window, maxSegment) })
            assertArrayEquals(segment.payload, back.payload)
            val whole = checkNotNull(IpPacket.parse(bytes))
            val check = IpPacket.pseudoHeader(app, dns, IpPacket.TCP, whole.payload.size)
            assertEquals("the checksum of a right segment is zero", 0, IpPacket.checksum(whole.payload, 0, whole.payload.size, check))
        }
        val fragment = UdpPacket(v4App, APP_PORT, v4Dns, 53, question).encode().also { it[6] = 0x20 }
        assertNull(IpPacket.parse(fragment))
    }
}
