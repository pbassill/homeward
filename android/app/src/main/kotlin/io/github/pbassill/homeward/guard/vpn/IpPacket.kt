package io.github.pbassill.homeward.guard.vpn

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xff

internal fun ByteArray.u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)

internal fun ByteArray.i32(at: Int): Int = (u16(at) shl 16) or u16(at + 2)

internal fun ByteArray.putU16(at: Int, value: Int) {
    this[at] = (value ushr 8).toByte()
    this[at + 1] = value.toByte()
}

internal fun ByteArray.putI32(at: Int, value: Int) {
    putU16(at, value ushr 16)
    putU16(at + 2, value)
}

/** One whole IPv4 or IPv6 packet. Addresses are raw, 4 or 16 bytes. */
class IpPacket(val protocol: Int, val source: ByteArray, val destination: ByteArray, val payload: ByteArray) {
    fun encode(): ByteArray {
        require(source.size == destination.size && (source.size == 4 || source.size == 16)) { "addresses must be the same family" }
        val v4 = source.size == 4
        val header = if (v4) IPV4_HEADER else IPV6_HEADER
        require(header + payload.size <= MAX_PACKET) { "payload is too large" }
        val out = ByteArray(header + payload.size)
        if (v4) {
            out[0] = 0x45
            out.putU16(2, out.size)
            out[6] = 0x40 // do not fragment
            out[8] = TTL
            out[9] = protocol.toByte()
            source.copyInto(out, 12)
            destination.copyInto(out, 16)
            out.putU16(10, checksum(out, 0, IPV4_HEADER, 0))
        } else {
            out[0] = 0x60
            out.putU16(4, payload.size)
            out[6] = protocol.toByte()
            out[7] = TTL
            source.copyInto(out, 8)
            destination.copyInto(out, 24)
        }
        payload.copyInto(out, header)
        return out
    }

    companion object {
        const val TCP = 6
        const val UDP = 17
        private const val IPV4_HEADER = 20
        private const val IPV6_HEADER = 40
        private const val MAX_PACKET = 65_535
        private const val TTL: Byte = 64

        /** Null for anything that is not one whole packet, including fragments. */
        fun parse(buffer: ByteArray, length: Int = buffer.size): IpPacket? {
            if (length !in 1..buffer.size) return null
            return when (buffer.u8(0) ushr 4) {
                4 -> parseIpv4(buffer, length)
                6 -> parseIpv6(buffer, length)
                else -> null
            }
        }

        private fun parseIpv4(buffer: ByteArray, length: Int): IpPacket? {
            if (length < IPV4_HEADER) return null
            val header = (buffer.u8(0) and 0xf) * 4
            val total = buffer.u16(2)
            if (header < IPV4_HEADER || total !in header..length || buffer.u16(6) and 0x3fff != 0) return null
            return IpPacket(buffer.u8(9), buffer.copyOfRange(12, 16), buffer.copyOfRange(16, 20), buffer.copyOfRange(header, total))
        }

        private fun parseIpv6(buffer: ByteArray, length: Int): IpPacket? {
            if (length < IPV6_HEADER) return null
            val total = IPV6_HEADER + buffer.u16(4)
            if (total > length) return null
            return IpPacket(buffer.u8(6), buffer.copyOfRange(8, 24), buffer.copyOfRange(24, 40), buffer.copyOfRange(IPV6_HEADER, total))
        }

        /** The Internet checksum of part of [bytes], with [start] added in. */
        fun checksum(bytes: ByteArray, from: Int, length: Int, start: Long): Int {
            var sum = start
            var at = from
            val end = from + length
            while (at + 1 < end) {
                sum += bytes.u16(at)
                at += 2
            }
            if (at < end) sum += bytes.u8(at) shl 8
            while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
            return sum.inv().toInt() and 0xffff
        }

        /** The part of a TCP or UDP checksum that covers the addresses. */
        fun pseudoHeader(source: ByteArray, destination: ByteArray, protocol: Int, length: Int): Long {
            var sum = protocol.toLong() + length
            for (address in listOf(source, destination)) {
                for (at in address.indices step 2) sum += address.u16(at)
            }
            return sum
        }
    }
}
