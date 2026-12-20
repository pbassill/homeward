package io.github.pbassill.homeward.core.crypto

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature

/** Makes ECDSA P-256 / SHA-256 signatures in DER. On a phone the key never leaves the Keystore. */
fun interface Signer {
    fun sign(message: ByteArray): ByteArray
}

class PrivateKeySigner(private val key: PrivateKey) : Signer {
    override fun sign(message: ByteArray): ByteArray = Signature.getInstance(Signatures.ALGORITHM).run {
        initSign(key)
        update(message)
        sign()
    }
}

object Signatures {
    const val ALGORITHM = "SHA256withECDSA"

    fun verify(key: PublicKey, message: ByteArray, signature: ByteArray): Boolean {
        if (!isStrictDer(signature)) return false
        return try {
            Signature.getInstance(ALGORITHM).run {
                initVerify(key)
                update(message)
                verify(signature)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    /** SEQUENCE of two minimal positive integers and nothing else, so every platform agrees on what is valid. */
    private fun isStrictDer(sig: ByteArray): Boolean {
        if (sig.size !in 8..72 || sig[0] != 0x30.toByte() || sig[1].toInt() != sig.size - 2) return false
        val afterR = integerEnd(sig, 2) ?: return false
        return integerEnd(sig, afterR) == sig.size
    }

    private fun integerEnd(sig: ByteArray, at: Int): Int? {
        if (at + 2 > sig.size || sig[at] != 2.toByte()) return null
        val length = sig[at + 1].toInt()
        val start = at + 2
        if (length !in 1..33 || start + length > sig.size) return null
        if (length > 1 && sig[start] == 0.toByte() && sig[start + 1] >= 0) return null
        val value = BigInteger(sig.copyOfRange(start, start + length))
        return if (value.signum() > 0 && value < P256.order) start + length else null
    }
}
