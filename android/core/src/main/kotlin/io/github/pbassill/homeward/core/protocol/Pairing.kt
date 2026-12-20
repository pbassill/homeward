package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.hmacSha256
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.requireProtocol
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/**
 * What the pairing QR code carries (PROTOCOL 8.2). It holds the family's secrets: show it on
 * screen only, and never log, copy or save it.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PairingCode(
    val v: Int,
    val relay: String,
    val family: String,
    val joinId: String,
    val joinSecret: String,
    val issuer: String,
    val issuerPub: String,
    val role: Role,
    val familyKey: String,
    val parentsPub: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val parentsPriv: String? = null,
    val expiresAt: Long,
) {
    fun encode(): String = PREFIX + B64u.encode(HomewardJson.encodeToString(serializer(), this).toByteArray())

    fun isExpired(now: Long): Boolean = now >= expiresAt

    override fun toString(): String = "PairingCode(role=$role)"

    private fun validate(allowLoopbackHttp: Boolean) {
        requireProtocol(v == 1) { "unsupported pairing code version" }
        requireProtocol(RelayUrl.normalise(relay, allowLoopbackHttp) != null) { "pairing code has a bad relay address" }
        requireProtocol(listOf(family, joinId, issuer).all(Ids::isValid)) { "pairing code has an invalid id" }
        requireProtocol(B64u.decode(joinSecret, SECRET_BYTES) != null) { "pairing code has a bad join secret" }
        requireProtocol(B64u.decode(familyKey, AesGcm.KEY_BYTES) != null) { "pairing code has a bad family key" }
        P256.decodePublic(issuerPub)
        val parents = P256.decodePublic(parentsPub)
        if (role == Role.CHILD) {
            requireProtocol(parentsPriv == null) { "a child's pairing code must not carry the parents' private key" }
        } else {
            val raw = parentsPriv?.let { B64u.decode(it, P256.PRIVATE_BYTES) }
                ?: throw ProtocolException("a parent's pairing code needs the parents' private key")
            requireProtocol(P256.isPair(P256.decodePrivate(raw), parents)) { "the parents' keys do not match" }
        }
    }

    companion object {
        const val SECRET_BYTES = 32
        private const val PREFIX = "homeward:"

        fun looksLikeOne(text: String): Boolean = text.startsWith(PREFIX)

        fun parse(text: String, allowLoopbackHttp: Boolean = false): PairingCode {
            requireProtocol(looksLikeOne(text)) { "not a Homeward code" }
            val bytes = B64u.decode(text.removePrefix(PREFIX)) ?: throw ProtocolException("pairing code is damaged")
            val code = try {
                HomewardJson.decodeFromString(serializer(), bytes.decodeToString())
            } catch (_: SerializationException) {
                // The cause would quote the code, and the code is secret.
                throw ProtocolException("pairing code is damaged")
            }
            code.validate(allowLoopbackHttp)
            return code
        }
    }
}

/** Proves to the issuing parent that the joining phone saw the code. */
object JoinMac {
    fun compute(joinSecret: ByteArray, family: String, joinId: String, device: String, signPub: String): String =
        B64u.encode(hmacSha256(joinSecret, message(family, joinId, device, signPub).toByteArray()))

    fun verify(mac: String, joinSecret: ByteArray, family: String, joinId: String, device: String, signPub: String): Boolean =
        MessageDigest.isEqual(mac.toByteArray(), compute(joinSecret, family, joinId, device, signPub).toByteArray())

    internal fun message(family: String, joinId: String, device: String, signPub: String): String =
        canonical("homeward-join-v1", family, joinId, device, signPub)
}
