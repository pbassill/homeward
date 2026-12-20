package io.github.pbassill.homeward.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.encoding.B64u
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The two keys that never leave this phone: one proves who we are, the other protects saved secrets. */
interface KeyVault {
    /** Makes a new signing key, replacing any old one, and returns its public half as base64url. */
    fun createSigningKey(): String

    /** Signs with the key from [createSigningKey]. Works before the first unlock. */
    val signer: Signer

    fun wrap(plain: ByteArray): ByteArray

    /**
     * Throws [ProtocolException] only if [wrapped] can never be read: it was altered, or the key has gone.
     * Any other failure may pass, so nothing may be thrown away because of it.
     */
    fun unwrap(wrapped: ByteArray): ByteArray

    fun deleteAll()
}

/** [KeyVault] in the Android Keystore. Neither key asks for user authentication, so an SOS can be signed at any time. */
class KeystoreVault : KeyVault {
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(PROVIDER).apply { load(null) } }

    override fun createSigningKey(): String {
        val spec = KeyGenParameterSpec.Builder(SIGNING_KEY, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()
        val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
            .apply { initialize(spec) }
            .generateKeyPair()
        return B64u.encode(P256.encodePublic(pair.public))
    }

    override val signer = Signer { message ->
        val key = keyStore.getKey(SIGNING_KEY, null) as? PrivateKey
            ?: throw GeneralSecurityException("the signing key is missing")
        Signature.getInstance(Signatures.ALGORITHM).run {
            initSign(key)
            update(message)
            sign()
        }
    }

    override fun wrap(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, wrappingKey()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        val key = keyStore.getKey(WRAPPING_KEY, null) as? SecretKey ?: throw ProtocolException("the wrapping key is missing")
        if (wrapped.size <= IV_BYTES) throw ProtocolException("wrapped data is too short")
        return try {
            Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, IV_BYTES))
                doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
            }
        } catch (e: AEADBadTagException) {
            throw ProtocolException("could not unwrap", e)
        }
    }

    override fun deleteAll() {
        keyStore.deleteEntry(SIGNING_KEY)
        keyStore.deleteEntry(WRAPPING_KEY)
    }

    private fun wrappingKey(): SecretKey {
        (keyStore.getKey(WRAPPING_KEY, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(WRAPPING_KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val SIGNING_KEY = "homeward-signing"
        const val WRAPPING_KEY = "homeward-wrapping"
    }
}
