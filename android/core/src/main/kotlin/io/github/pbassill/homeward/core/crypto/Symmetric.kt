package io.github.pbassill.homeward.core.crypto

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.requireProtocol
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val random = SecureRandom()

fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(message)
    }

/** HKDF-SHA256 (RFC 5869). */
fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    require(length in 1..255 * 32)
    val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
    var block = ByteArray(0)
    var out = ByteArray(0)
    var counter = 1
    while (out.size < length) {
        block = hmacSha256(prk, block + info + counter.toByte())
        out += block
        counter++
    }
    return out.copyOf(length)
}

/** AES-256-GCM with a 12-byte nonce and the 16-byte tag appended. */
object AesGcm {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16

    fun newNonce(): ByteArray = randomBytes(NONCE_BYTES)

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain)

    /** Throws [ProtocolException] if anything was altered or the key is wrong. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        requireProtocol(sealed.size >= TAG_BYTES) { "ciphertext is too short" }
        return try {
            cipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(sealed)
        } catch (e: GeneralSecurityException) {
            throw ProtocolException("could not decrypt", e)
        }
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher {
        requireProtocol(key.size == KEY_BYTES && nonce.size == NONCE_BYTES) { "bad key or nonce length" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(aad)
        }
    }
}
