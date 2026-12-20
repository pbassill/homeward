package io.github.pbassill.homeward.core.net

/** Walks one DNS packet. Returns null, and never throws, when the packet is malformed. */
internal class DnsReader(private val packet: ByteArray) {
    class Header(val id: Int, val flags: Int, val questions: Int, val answers: Int)

    var position = 0
        private set

    fun header(): Header? {
        if (packet.size < HEADER_BYTES) return null
        position = HEADER_BYTES
        return Header(packet.u16(0), packet.u16(2), packet.u16(4), packet.u16(6))
    }

    fun u16(): Int? {
        if (position + 2 > packet.size) return null
        return packet.u16(position).also { position += 2 }
    }

    /** Lower case, dots between labels, "" for the root. Follows compression, but never in circles. */
    fun name(): String? {
        val labels = StringBuilder()
        var at = position
        var end = -1
        var total = 0
        var pointers = 0
        while (true) {
            val length = packet.u8(at) ?: return null
            when {
                length == 0 -> {
                    position = if (end >= 0) end else at + 1
                    return labels.toString()
                }
                length and 0xc0 == 0xc0 -> {
                    val low = packet.u8(at + 1) ?: return null
                    if (end < 0) end = at + 2
                    if (++pointers > MAX_POINTERS) return null
                    at = (length and 0x3f shl 8) or low
                }
                length and 0xc0 != 0 -> return null
                else -> {
                    total += length + 1
                    if (total >= MAX_NAME_BYTES || at + 1 + length > packet.size) return null
                    if (labels.isNotEmpty()) labels.append('.')
                    for (i in at + 1..at + length) labels.append(labelChar(packet[i]) ?: return null)
                    at += 1 + length
                }
            }
        }
    }

    fun record(): DnsAnswer? {
        name() ?: return null
        val type = u16() ?: return null
        u16() ?: return null
        val ttlHigh = u16() ?: return null
        val ttlLow = u16() ?: return null
        val length = u16() ?: return null
        if (position + length > packet.size) return null
        val data = packet.copyOfRange(position, position + length)
        position += length
        return DnsAnswer(type, (ttlHigh.toLong() shl 16) or ttlLow.toLong(), data)
    }

    /** A dot or control byte inside a label could make a blocked name look like an allowed one. */
    private fun labelChar(byte: Byte): Char? {
        val char = byte.toInt().toChar()
        return if (byte <= 0x20 || byte == 0x7f.toByte() || char == '.') null else char.lowercaseChar()
    }

    private companion object {
        const val HEADER_BYTES = 12
        const val MAX_NAME_BYTES = 255
        const val MAX_POINTERS = 16
    }
}
