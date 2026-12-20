package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.encoding.HomewardJson
import kotlinx.serialization.Serializable
import java.io.File

/** `testdata/vectors.json`, written by the relay's code. Unknown members fail, so that no new case is missed. */
@Serializable
data class SharedVectors(
    val note: String,
    val version: Int,
    val keys: Keys,
    val envelopes: List<EnvelopeCase>,
    val hkdf: HkdfCase,
    val signatures: List<SignatureCase>,
    val auth: SignatureCase,
    val roster: RosterCases,
    val join: JoinCase,
    val name: NameCase,
    val media: MediaCase,
    val pairing: PairingCase,
    val negative: Negative,
) {
    @Serializable
    data class Keys(
        val note: String,
        val family: String,
        val familyKey: String,
        val parentsPriv: String,
        val parentsPub: String,
        val devices: List<Device>,
    )

    @Serializable
    data class Device(val label: String, val id: String, val role: Role, val signPriv: String, val signPub: String)

    @Serializable
    data class EnvelopeCase(
        val name: String,
        val ephemeralPriv: String,
        val plaintext: String,
        val header: String,
        val signedString: String,
        val signPub: String,
        val envelope: Envelope,
    )

    @Serializable
    data class HkdfCase(
        val ephemeralPriv: String,
        val epk: String,
        val parentsPub: String,
        val z: String,
        val salt: String,
        val info: String,
        val key: String,
    )

    @Serializable
    data class SignatureCase(val name: String, val signPub: String, val message: String, val sig: String, val valid: Boolean)

    @Serializable
    data class RosterCases(
        val held: SignedRoster,
        val heldBody: String,
        val signedString: String,
        val signPub: String,
        val next: List<NextRoster>,
        val chains: List<Chain>,
    )

    /** Every step is applied in turn until one fails. Then the phone must hold the version [endsAt]. */
    @Serializable
    data class Chain(val name: String, val held: SignedRoster, val steps: List<SignedRoster>, val valid: Boolean, val endsAt: Long)

    @Serializable
    data class NextRoster(val name: String, val roster: SignedRoster, val valid: Boolean)

    @Serializable
    data class JoinCase(
        val joinSecret: String,
        val joinId: String,
        val device: String,
        val signPub: String,
        val message: String,
        val mac: String,
    )

    @Serializable
    data class NameCase(val device: String, val plaintext: String, val aad: String, val nameNonce: String, val nameCt: String)

    @Serializable
    data class MediaCase(
        val device: String,
        val signPub: String,
        val sosId: String,
        val track: String,
        val seq: Int,
        val startedAt: Long,
        val ephemeralPriv: String,
        val nonce: String,
        val plaintext: String,
        val aad: String,
        val signedString: String,
        val frame: String,
    )

    @Serializable
    data class PairingCase(val code: String, val json: String)

    @Serializable
    data class Negative(
        val open: List<OpenCase>,
        val verify: List<VerifyCase>,
        val header: List<VerifyCase>,
        val points: List<TextCase>,
        val ids: List<TextCase>,
        val media: List<BadFrame>,
        val joinMacs: List<TextCase>,
    )

    @Serializable
    data class OpenCase(val name: String, val familyKey: String, val parentsPriv: String, val envelope: Envelope)

    @Serializable
    data class VerifyCase(val name: String, val envelope: Envelope, val signPub: String = "")

    @Serializable
    data class TextCase(val name: String, val value: String)

    @Serializable
    data class BadFrame(val name: String, val seq: Int, val frame: String)

    companion object {
        fun load(): SharedVectors {
            val path = checkNotNull(System.getProperty("homeward.vectors")) { "homeward.vectors is not set" }
            val file = File(path)
            check(file.isFile) { "The shared vectors are missing. Run the generator in relay/cmd/vectors." }
            val strict = kotlinx.serialization.json.Json(HomewardJson) { ignoreUnknownKeys = false }
            return strict.decodeFromString(serializer(), file.readText())
        }
    }
}
