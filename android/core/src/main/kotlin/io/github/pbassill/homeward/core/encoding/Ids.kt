package io.github.pbassill.homeward.core.encoding

import java.security.SecureRandom

/** 16 random bytes as 22 base64url characters. */
object Ids {
    const val BYTES = 16
    private val random = SecureRandom()

    fun random(): String = B64u.encode(ByteArray(BYTES).also(random::nextBytes))

    fun isValid(id: String): Boolean = id.length == 22 && B64u.decode(id, BYTES) != null
}
