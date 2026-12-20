package io.github.pbassill.homeward.core.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UdpPacketTest {
    private val v4 = UdpPacket(byteArrayOf(10, 0, 0, 2), 40000, byteArrayOf(10, 0, 0, 1), 53, "query".toByteArray())
    private val v6 = UdpPacket(ByteArray(16) { it.toByte() }, 40000, ByteArray(16) { (it + 1).toByte() }, 53, "odd".toByteArray())

    /** A correct packet sums to all ones when its own checksum is included. */
    private fun onesSum(bytes: ByteArray): Int {
        var sum = (bytes + ByteArray(bytes.size % 2)).asList().chunked(2).sumOf { (it[0].toInt() and 0xff shl 8) + (it[1].toInt() and 0xff) }
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum ushr 16)
        return sum
    }

    @Test
    fun `replies go back where they came from`() {
        for (packet in listOf(v4, v6)) {
            val back = checkNotNull(UdpPacket.parse(packet.reply("answer".toByteArray())))
            assertArrayEquals(packet.destination, back.source)
            assertArrayEquals(packet.source, back.destination)
            assertEquals(53 to 40000, back.sourcePort to back.destinationPort)
            assertEquals("answer", back.payload.decodeToString())
        }
    }

    @Test
    fun `checksums are right`() {
        val packet = v4.encode()
        assertEquals(0xffff, onesSum(packet.copyOf(20)))
        for ((sample, header) in listOf(v4 to 20, v6 to 40)) {
            val udp = sample.encode().drop(header).toByteArray()
            val pseudo = sample.source + sample.destination + byteArrayOf(0, 17, 0, udp.size.toByte())
            assertEquals(0xffff, onesSum(pseudo + udp))
        }
    }

    @Test
    fun `anything else is ignored`() {
        val packet = v4.encode()
        assertNull("TCP", UdpPacket.parse(packet.copyOf().also { it[9] = 6 }))
        assertNull("fragment", UdpPacket.parse(packet.copyOf().also { it[7] = 1 }))
        assertNull("cut short", UdpPacket.parse(packet, packet.size - 1))
        assertNull("bad UDP length", UdpPacket.parse(packet.copyOf().also { it[25] = 120 }))
        assertNull("empty", UdpPacket.parse(ByteArray(0)))
        assertEquals("buffers are larger than packets", "query", UdpPacket.parse(packet + ByteArray(50), packet.size)?.payload?.decodeToString())
    }
}
