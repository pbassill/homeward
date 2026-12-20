package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.requireProtocol
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import java.security.PublicKey

@Serializable
data class RosterDevice(
    val id: String,
    val role: Role,
    val signPub: String,
    val nameNonce: String,
    val nameCt: String,
) {
    fun publicKey(): PublicKey = P256.decodePublic(signPub)
}

/** Who is in the family (PROTOCOL 5). Hold one only if it came from [Rosters]. */
@Serializable
data class Roster(
    val v: Int,
    val family: String,
    val version: Long,
    val ts: Long,
    val devices: List<RosterDevice>,
) {
    fun device(id: String): RosterDevice? = devices.firstOrNull { it.id == id }

    internal fun validate() {
        requireProtocol(v == 1) { "unsupported roster version" }
        requireProtocol(Ids.isValid(family)) { "roster has an invalid family" }
        requireProtocol(version in 1..MAX_TIMESTAMP && ts in 0..MAX_TIMESTAMP) { "roster number is out of range" }
        requireProtocol(devices.size in 1..MAX_DEVICES) { "roster has too many or too few phones" }
        requireProtocol(devices.any { it.role == Role.PARENT }) { "roster has no parent" }
        requireProtocol(devices.distinctBy { it.id }.size == devices.size) { "roster repeats an id" }
        requireProtocol(devices.distinctBy { it.signPub }.size == devices.size) { "roster repeats a key" }
        devices.forEach {
            requireProtocol(Ids.isValid(it.id)) { "roster has an invalid phone id" }
            it.publicKey()
            requireProtocol(B64u.decode(it.nameNonce, AesGcm.NONCE_BYTES) != null) { "roster has an invalid name nonce" }
            val nameSize = B64u.decode(it.nameCt)?.size ?: -1
            requireProtocol(nameSize in AesGcm.TAG_BYTES..MAX_NAME_CT_BYTES) { "roster has an invalid name" }
        }
    }

    companion object {
        const val MAX_DEVICES = 16
        private const val MAX_NAME_CT_BYTES = 1024
    }
}

@Serializable
data class SignedRoster(val body: String, val by: String, val sig: String) {
    internal fun signedString(): String = canonical("homeward-roster-v1", body)

    internal fun parse(): Roster {
        requireProtocol(body.length <= MAX_BODY_CHARS) { "roster is too long" }
        val bytes = B64u.decode(body) ?: throw ProtocolException("roster body is not base64url")
        val roster = try {
            HomewardJson.decodeFromString(Roster.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (e: SerializationException) {
            throw ProtocolException("roster body is not a roster", e)
        } catch (e: CharacterCodingException) {
            throw ProtocolException("roster body is not UTF-8", e)
        }
        roster.validate()
        return roster
    }

    internal fun isSignedBy(signPub: PublicKey): Boolean =
        B64u.decode(sig)?.let { Signatures.verify(signPub, signedString().toByteArray(), it) } ?: false

}

private const val MAX_BODY_CHARS = 32 * 1024 * 4 / 3 + 4

/** The only ways to turn a signed roster into one that may be trusted. */
object Rosters {
    /** For a new phone: only the parent named in the pairing code can vouch for the first roster. */
    fun verifyFirst(signed: SignedRoster, family: String, issuer: String, issuerPub: String): Roster {
        val roster = signed.parse()
        requireProtocol(roster.family == family) { "roster is for another family" }
        requireProtocol(signed.by == issuer && signed.isSignedBy(P256.decodePublic(issuerPub))) {
            "roster is not signed by the phone that showed the code"
        }
        val listed = roster.device(issuer)
        requireProtocol(listed?.role == Role.PARENT && listed.signPub == issuerPub) { "the roster's signer is not a parent in it" }
        return roster
    }

    /** For every later roster: signed by a parent in the one already held, and strictly newer. */
    fun verifyNext(held: Roster, signed: SignedRoster): Roster {
        val roster = signed.parse()
        requireProtocol(roster.family == held.family) { "roster is for another family" }
        requireProtocol(roster.version > held.version) { "roster is not newer" }
        val signer = held.device(signed.by)
        requireProtocol(signer?.role == Role.PARENT) { "roster is not signed by a parent we know" }
        requireProtocol(signed.isSignedBy(signer!!.publicKey())) { "roster signature is wrong" }
        return roster
    }

    /** @property complete whether every step passed. If not, [roster] is the last one that did. */
    data class Followed(val roster: Roster, val signed: SignedRoster, val complete: Boolean)

    /**
     * Applies every roster since [held], oldest first (PROTOCOL 5.1). It stops at the first that does not pass and
     * keeps the one before it, which may be the removal of the parent who signed the bad one.
     */
    fun follow(held: Roster, signed: SignedRoster, steps: List<SignedRoster>): Followed {
        var at = Followed(held, signed, complete = true)
        for (step in steps) {
            val next = try {
                verifyNext(at.roster, step)
            } catch (_: ProtocolException) {
                return at.copy(complete = false)
            }
            at = Followed(next, step, complete = true)
        }
        return at
    }

    /** The version a roster claims, which nobody has verified. Only for choosing what to ask the relay next. */
    fun claimedVersion(signed: SignedRoster): Long = signed.parse().version

    fun sign(roster: Roster, by: String, signer: Signer): SignedRoster {
        roster.validate()
        val body = B64u.encode(HomewardJson.encodeToString(Roster.serializer(), roster).toByteArray())
        val draft = SignedRoster(body, by, "")
        return draft.copy(sig = B64u.encode(signer.sign(draft.signedString().toByteArray())))
    }
}
