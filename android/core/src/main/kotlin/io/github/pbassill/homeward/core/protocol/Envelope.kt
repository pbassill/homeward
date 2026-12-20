package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.sha256
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.requireProtocol
import kotlinx.serialization.Serializable

/** The unit of messaging (PROTOCOL 4). Fields stay as sent, because the signature covers the text. */
@Serializable
data class Envelope(
    val v: Int,
    val id: String,
    val family: String,
    val from: String,
    val to: String,
    val retain: String,
    val ts: Long,
    val key: String,
    val epk: String,
    val nonce: String,
    val ct: String,
    val sig: String,
) {
    /** Also the AES-GCM additional data. Throws if a field contains a newline. */
    fun header(): String = canonical("homeward-env-v1", id, family, from, to, retain, ts.toString(), key, epk)

    fun signedString(): String {
        val sealed = B64u.decode(ct) ?: throw ProtocolException("ct is not base64url")
        return canonical(header(), nonce, sealed)
    }

    private fun canonical(header: String, nonce: String, sealed: ByteArray): String {
        requireProtocol('\n' !in nonce) { "nonce contains a newline" }
        return "$header\n$nonce\n${B64u.encode(sha256(sealed))}"
    }

    /** Checks every field except whether the signature is right and the sender is entitled. */
    fun validate() {
        requireProtocol(v == VERSION) { "unsupported envelope version" }
        requireProtocol(Ids.isValid(id) && Ids.isValid(family) && Ids.isValid(from)) { "envelope has an invalid id" }
        requireProtocol(Address.isValid(to)) { "envelope has an invalid addressee" }
        requireProtocol(Retain.isValid(retain)) { "envelope has an invalid retain" }
        requireProtocol(ts in 0..MAX_TIMESTAMP) { "envelope time is out of range" }
        when (key) {
            SealKey.F.name -> requireProtocol(epk.isEmpty()) { "epk must be empty for key F" }
            SealKey.P.name -> P256.decodePublic(epk)
            else -> throw ProtocolException("unknown sealing key")
        }
        requireProtocol(B64u.decode(nonce, AesGcm.NONCE_BYTES) != null) { "nonce is invalid" }
        val size = B64u.decode(ct)?.size ?: -1
        requireProtocol(size in AesGcm.TAG_BYTES..MAX_CT_BYTES) { "ct is invalid" }
        requireProtocol(B64u.decode(sig)?.size in 8..72) { "sig is not a signature" }
    }

    companion object {
        const val VERSION = 1
        const val MAX_CT_BYTES = 64 * 1024

        /** The relay takes no more than this from a child phone. */
        const val MAX_CHILD_CT_BYTES = 4 * 1024
    }
}

/** Which key seals an envelope: the family key or the parents' key pair. */
enum class SealKey { F, P }

object Address {
    const val ALL = "all"
    const val PARENTS = "parents"
    const val CHILDREN = "children"

    fun isValid(to: String): Boolean = to == ALL || to == PARENTS || to == CHILDREN || Ids.isValid(to)

    /** Whether a phone with this [device] id and [role] is one that [to] names. */
    fun covers(to: String, device: String, role: Role): Boolean = when (to) {
        ALL -> true
        PARENTS -> role == Role.PARENT
        CHILDREN -> role == Role.CHILD
        else -> to == device
    }
}

object Retain {
    const val QUEUE = "queue"
    const val LIVE = "live"
    private const val LATEST = "latest:"
    private val slot = Regex("[a-z0-9._-]{1,64}")

    fun latest(name: String): String {
        requireProtocol(slot.matches(name)) { "invalid slot name" }
        return LATEST + name
    }

    fun isValid(retain: String): Boolean = retain == QUEUE || retain == LIVE ||
        (retain.startsWith(LATEST) && slot.matches(retain.removePrefix(LATEST)))
}
