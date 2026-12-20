package io.github.pbassill.homeward.guard.vpn

/** One TCP segment. [seq] and [ack] are 32-bit numbers that wrap round, so compare them only by subtraction. */
class TcpSegment(
    val source: ByteArray,
    val sourcePort: Int,
    val destination: ByteArray,
    val destinationPort: Int,
    val seq: Int,
    val ack: Int,
    val flags: Int,
    val window: Int = MAX_WINDOW,
    val payload: ByteArray = ByteArray(0),
    val maxSegment: Int? = null,
) {
    val isSyn get() = flags and SYN != 0
    val isAck get() = flags and ACK != 0
    val isFin get() = flags and FIN != 0
    val isRst get() = flags and RST != 0

    /** How far this segment moves the sequence number on. */
    val span: Int get() = payload.size + (if (isSyn) 1 else 0) + (if (isFin) 1 else 0)

    /** The refusal that RFC 9293 asks for when nothing is listening. */
    fun refusal(): TcpSegment = if (isAck) {
        TcpSegment(destination, destinationPort, source, sourcePort, ack, 0, RST, 0)
    } else {
        TcpSegment(destination, destinationPort, source, sourcePort, 0, seq + span, RST or ACK, 0)
    }

    fun encode(): ByteArray {
        val options = if (maxSegment == null) 0 else MSS_OPTION_BYTES
        val tcp = ByteArray(HEADER + options + payload.size)
        tcp.putU16(0, sourcePort)
        tcp.putU16(2, destinationPort)
        tcp.putI32(4, seq)
        tcp.putI32(8, ack)
        tcp[12] = ((HEADER + options) / 4 shl 4).toByte()
        tcp[13] = flags.toByte()
        tcp.putU16(14, window)
        if (maxSegment != null) {
            tcp[HEADER] = MSS_OPTION
            tcp[HEADER + 1] = MSS_OPTION_BYTES.toByte()
            tcp.putU16(HEADER + 2, maxSegment)
        }
        payload.copyInto(tcp, HEADER + options)
        tcp.putU16(16, IpPacket.checksum(tcp, 0, tcp.size, IpPacket.pseudoHeader(source, destination, IpPacket.TCP, tcp.size)))
        return IpPacket(IpPacket.TCP, source, destination, tcp).encode()
    }

    companion object {
        const val FIN = 0x01
        const val SYN = 0x02
        const val RST = 0x04
        const val PSH = 0x08
        const val ACK = 0x10
        const val MAX_WINDOW = 65_535
        private const val HEADER = 20
        private const val MSS_OPTION: Byte = 2
        private const val MSS_OPTION_BYTES = 4

        /** Null for anything that is not one whole TCP segment. */
        fun parse(packet: IpPacket): TcpSegment? {
            val tcp = packet.payload
            if (packet.protocol != IpPacket.TCP || tcp.size < HEADER) return null
            val data = (tcp.u8(12) ushr 4) * 4
            if (data !in HEADER..tcp.size) return null
            return TcpSegment(
                source = packet.source,
                sourcePort = tcp.u16(0),
                destination = packet.destination,
                destinationPort = tcp.u16(2),
                seq = tcp.i32(4),
                ack = tcp.i32(8),
                flags = tcp.u8(13),
                window = tcp.u16(14),
                payload = tcp.copyOfRange(data, tcp.size),
                maxSegment = maxSegmentIn(tcp, data),
            )
        }

        private fun maxSegmentIn(tcp: ByteArray, end: Int): Int? {
            var at = HEADER
            while (at < end) {
                when (val kind = tcp.u8(at)) {
                    0 -> return null
                    1 -> at++
                    else -> {
                        val length = if (at + 1 < end) tcp.u8(at + 1) else return null
                        if (length < 2 || at + length > end) return null
                        if (kind == MSS_OPTION.toInt() && length == MSS_OPTION_BYTES) return tcp.u16(at + 2)
                        at += length
                    }
                }
            }
            return null
        }
    }
}
