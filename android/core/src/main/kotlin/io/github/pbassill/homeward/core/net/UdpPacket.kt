package io.github.pbassill.homeward.core.net

/**
 * A UDP datagram as it appears on a VPN tunnel. [source] and [destination] are raw addresses of 4 or
 * 16 bytes.
 */
class UdpPacket(
    val source: ByteArray,
    val sourcePort: Int,
    val destination: ByteArray,
    val destinationPort: Int,
    val payload: ByteArray,
) {
    /** The whole packet that carries [payload] back to whoever sent this one. */
    fun reply(payload: ByteArray): ByteArray = UdpPacket(destination, destinationPort, source, sourcePort, payload).encode()

    fun encode(): ByteArray {
        require(source.size == destination.size && (source.size == 4 || source.size == 16)) { "addresses must be the same family" }
        val v4 = source.size == 4
        val ipBytes = if (v4) IPV4_HEADER else IPV6_HEADER
        val udpBytes = UDP_HEADER + payload.size
        require(ipBytes + udpBytes <= MAX_PACKET) { "payload is too large" }
        val out = ByteArray(ipBytes + udpBytes)
        if (v4) writeIpv4(out, udpBytes) else writeIpv6(out, udpBytes)
        out.putU16(ipBytes, sourcePort)
        out.putU16(ipBytes + 2, destinationPort)
        out.putU16(ipBytes + 4, udpBytes)
        payload.copyInto(out, ipBytes + UDP_HEADER)
        val pseudoHeader = sum(source, 0, source.size) + sum(destination, 0, destination.size) + UDP_PROTOCOL + udpBytes
        val checksum = finish(pseudoHeader + sum(out, ipBytes, udpBytes))
        // Zero would mean "no checksum", so UDP sends the equivalent all-ones value.
        out.putU16(ipBytes + 6, if (checksum == 0) 0xffff else checksum)
        return out
    }

    private fun writeIpv4(out: ByteArray, udpBytes: Int) {
        out[0] = 0x45
        out.putU16(2, IPV4_HEADER + udpBytes)
        out[6] = 0x40 // do not fragment
        out[8] = TTL
        out[9] = UDP_PROTOCOL.toByte()
        source.copyInto(out, 12)
        destination.copyInto(out, 16)
        out.putU16(10, finish(sum(out, 0, IPV4_HEADER)))
    }

    private fun writeIpv6(out: ByteArray, udpBytes: Int) {
        out[0] = 0x60
        out.putU16(4, udpBytes)
        out[6] = UDP_PROTOCOL.toByte()
        out[7] = TTL
        source.copyInto(out, 8)
        destination.copyInto(out, 24)
    }

    companion object {
        private const val IPV4_HEADER = 20
        private const val IPV6_HEADER = 40
        private const val UDP_HEADER = 8
        private const val UDP_PROTOCOL = 17
        private const val MAX_PACKET = 65_535
        private const val TTL: Byte = 64

        /** Returns null for anything that is not one whole UDP datagram. */
        fun parse(buffer: ByteArray, length: Int = buffer.size): UdpPacket? {
            if (length !in 1..buffer.size) return null
            return when (buffer[0].toInt() and 0xf0) {
                0x40 -> parseIpv4(buffer, length)
                0x60 -> parseIpv6(buffer, length)
                else -> null
            }
        }

        private fun parseIpv4(buffer: ByteArray, length: Int): UdpPacket? {
            if (length < IPV4_HEADER || buffer[9].toInt() != UDP_PROTOCOL) return null
            val header = (buffer[0].toInt() and 0xf) * 4
            val total = buffer.u16(2)
            val fragment = buffer.u16(6) and 0x3fff
            if (header < IPV4_HEADER || total > length || fragment != 0) return null
            return parseUdp(buffer, header, total, buffer.copyOfRange(12, 16), buffer.copyOfRange(16, 20))
        }

        private fun parseIpv6(buffer: ByteArray, length: Int): UdpPacket? {
            if (length < IPV6_HEADER || buffer[6].toInt() != UDP_PROTOCOL) return null
            val total = IPV6_HEADER + buffer.u16(4)
            if (total > length) return null
            return parseUdp(buffer, IPV6_HEADER, total, buffer.copyOfRange(8, 24), buffer.copyOfRange(24, 40))
        }

        private fun parseUdp(buffer: ByteArray, at: Int, end: Int, source: ByteArray, destination: ByteArray): UdpPacket? {
            if (at + UDP_HEADER > end) return null
            val udpBytes = buffer.u16(at + 4)
            if (udpBytes < UDP_HEADER || at + udpBytes > end) return null
            val payload = buffer.copyOfRange(at + UDP_HEADER, at + udpBytes)
            return UdpPacket(source, buffer.u16(at), destination, buffer.u16(at + 2), payload)
        }

        private fun sum(bytes: ByteArray, from: Int, length: Int): Long {
            var total = 0L
            var at = from
            val end = from + length
            while (at + 1 < end) {
                total += bytes.u16(at)
                at += 2
            }
            if (at < end) total += (bytes[at].toInt() and 0xff shl 8)
            return total
        }

        private fun finish(sum: Long): Int {
            var folded = sum
            while (folded ushr 16 != 0L) folded = (folded and 0xffff) + (folded ushr 16)
            return folded.inv().toInt() and 0xffff
        }
    }
}
