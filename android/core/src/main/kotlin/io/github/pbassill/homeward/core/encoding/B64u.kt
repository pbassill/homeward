package io.github.pbassill.homeward.core.encoding

import java.util.Base64

/** base64url without padding, in its one canonical form. */
object B64u {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    /**
     * Returns null unless [text] is exactly what [encode] would produce. The platform decoder also
     * accepts padding and non-zero spare bits, which would give one value several spellings.
     */
    fun decode(text: String): ByteArray? {
        val bytes = try {
            decoder.decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { encode(it) == text }
    }

    fun decode(text: String, size: Int): ByteArray? = decode(text)?.takeIf { it.size == size }
}
