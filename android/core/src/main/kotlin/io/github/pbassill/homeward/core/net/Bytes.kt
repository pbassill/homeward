package io.github.pbassill.homeward.core.net

internal fun ByteArray.u8(at: Int): Int? = getOrNull(at)?.let { it.toInt() and 0xff }

internal fun ByteArray.u16(at: Int): Int = (this[at].toInt() and 0xff shl 8) or (this[at + 1].toInt() and 0xff)

internal fun ByteArray.putU16(at: Int, value: Int) {
    this[at] = (value ushr 8).toByte()
    this[at + 1] = value.toByte()
}
