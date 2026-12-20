package io.github.pbassill.homeward.core.crypto

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.requireProtocol
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/** P-256 keys in the raw forms the protocol uses. */
object P256 {
    const val PUBLIC_BYTES = 65
    const val PRIVATE_BYTES = 32
    private const val CURVE = "secp256r1"

    private val params: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec(CURVE)) }
            .getParameterSpec(ECParameterSpec::class.java)
    }
    private val prime: BigInteger by lazy { (params.curve.field as ECFieldFp).p }
    internal val order: BigInteger by lazy { params.order }

    fun generate(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(CURVE)) }.generateKeyPair()

    /** Throws unless [raw] is an uncompressed point that lies on the curve. */
    fun decodePublic(raw: ByteArray): PublicKey {
        requireProtocol(raw.size == PUBLIC_BYTES && raw[0] == 4.toByte()) { "public key is not an uncompressed P-256 point" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        requireProtocol(x < prime && y < prime && isOnCurve(x, y)) { "public key is not on the curve" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
    }

    fun decodePublic(text: String): PublicKey =
        decodePublic(B64u.decode(text) ?: throw ProtocolException("public key is not base64url"))

    fun isValidPublic(text: String): Boolean = try {
        decodePublic(text)
        true
    } catch (_: ProtocolException) {
        false
    }

    fun encodePublic(key: PublicKey): ByteArray {
        val point = (key as ECPublicKey).w
        return byteArrayOf(4) + fixed(point.affineX) + fixed(point.affineY)
    }

    fun decodePrivate(raw: ByteArray): PrivateKey {
        val s = BigInteger(1, raw)
        requireProtocol(raw.size == PRIVATE_BYTES && s.signum() > 0 && s < order) { "private key is out of range" }
        return KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(s, params))
    }

    fun encodePrivate(key: PrivateKey): ByteArray = fixed((key as ECPrivateKey).s)

    /** The 32-byte X coordinate of the shared point. */
    fun agree(private: PrivateKey, public: PublicKey): ByteArray = try {
        KeyAgreement.getInstance("ECDH").run {
            init(private)
            doPhase(public, true)
            generateSecret()
        }
    } catch (e: GeneralSecurityException) {
        throw ProtocolException("key agreement failed", e)
    }

    /** Whether the two halves belong together. */
    fun isPair(private: PrivateKey, public: PublicKey): Boolean {
        val probe = generate()
        return agree(private, probe.public).contentEquals(agree(probe.private, public))
    }

    private fun isOnCurve(x: BigInteger, y: BigInteger): Boolean {
        val right = x.multiply(x).add(params.curve.a).multiply(x).add(params.curve.b).mod(prime)
        return y.multiply(y).mod(prime) == right
    }

    private fun fixed(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        val out = ByteArray(32)
        val length = minOf(bytes.size, 32)
        bytes.copyInto(out, 32 - length, bytes.size - length, bytes.size)
        return out
    }
}
