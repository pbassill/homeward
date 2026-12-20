package io.github.pbassill.homeward.guard.recovery

import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.B64u
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** All that is kept of a recovery code. [rounds] is saved so that it can be raised later. */
@Serializable
data class CodeHash(val salt: String, val rounds: Int, val hash: String) {
    override fun toString(): String = "CodeHash"
}

/**
 * The code that lets a parent take Homeward off a child's phone without a network. 16 letters and digits,
 * 80 bits, in groups of four. It is Crockford's alphabet, which leaves out the letters I, L, O and U.
 */
object RecoveryCode {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val LENGTH = 16
    private const val GROUP = 4
    private const val ROUNDS = 600_000
    private const val HASH_BITS = 256

    fun generate(): String = randomBytes(LENGTH)
        .map { ALPHABET[it.toInt() and 31] }
        .chunked(GROUP)
        .joinToString("-") { it.joinToString("") }

    /** Forgives spaces, dashes, lower case, and letters mistaken for digits. Null if it cannot be a code. */
    fun normalise(typed: String): String? {
        val plain = typed.uppercase()
            .filterNot { it.isWhitespace() || it in "-–—" }
            .map { if (it == 'O') '0' else if (it == 'I' || it == 'L') '1' else it }
            .joinToString("")
        return plain.takeIf { it.length == LENGTH && it.all(ALPHABET::contains) }
    }

    /** Slow on purpose: about a second on a phone. */
    fun hash(code: String, rounds: Int = ROUNDS): CodeHash {
        val salt = randomBytes(16)
        return CodeHash(B64u.encode(salt), rounds, B64u.encode(derive(requireNotNull(normalise(code)), salt, rounds)))
    }

    fun matches(typed: String, saved: CodeHash): Boolean {
        val code = normalise(typed) ?: return false
        val salt = B64u.decode(saved.salt) ?: return false
        val expected = B64u.decode(saved.hash) ?: return false
        return MessageDigest.isEqual(expected, derive(code, salt, saved.rounds))
    }

    private fun derive(code: String, salt: ByteArray, rounds: Int): ByteArray {
        val spec = PBEKeySpec(code.toCharArray(), salt, rounds, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
