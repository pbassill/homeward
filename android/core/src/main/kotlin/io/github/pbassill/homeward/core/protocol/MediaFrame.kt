package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.crypto.ParentsSeal
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.crypto.sha256
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.requireProtocol
import java.security.PublicKey

enum class MediaTrack(val wire: String) {
    AV("av"), AUDIO("audio"), PHOTO("photo");

    companion object {
        fun of(wire: String): MediaTrack? = entries.firstOrNull { it.wire == wire }
    }
}

/** Says which recording a segment belongs to. It is signed and authenticated with the bytes. */
data class MediaSegmentInfo(
    val family: String,
    val device: String,
    val sosId: String,
    val track: MediaTrack,
    val seq: Int,
    val startedAt: Long,
) {
    init {
        requireProtocol(Ids.isValid(family) && Ids.isValid(device) && Ids.isValid(sosId)) { "segment has an invalid id" }
        requireProtocol(seq >= 0 && startedAt in 0..MAX_TIMESTAMP) { "segment number or time is out of range" }
    }

    internal fun aad(epk: String): String = canonical(
        "homeward-media-v1", family, device, sosId, track.wire, seq.toString(), startedAt.toString(), epk,
    )
}

/** The sealed binary form of one recorded segment (PROTOCOL 8.4). */
object MediaFrame {
    const val MAX_BYTES = 16 * 1024 * 1024
    private val MAGIC = "HWM1".toByteArray()
    private const val NONCE_AT = 4 + P256.PUBLIC_BYTES
    private const val SIG_LENGTH_AT = NONCE_AT + AesGcm.NONCE_BYTES
    private const val SIG_AT = SIG_LENGTH_AT + 2

    /** The most that sealing adds to a segment. */
    const val MAX_OVERHEAD = SIG_AT + 72 + AesGcm.TAG_BYTES

    fun seal(info: MediaSegmentInfo, plain: ByteArray, parentsPub: PublicKey, signer: Signer): ByteArray =
        seal(info, plain, ParentsSeal.Sender(parentsPub), AesGcm.newNonce(), signer)

    internal fun seal(
        info: MediaSegmentInfo,
        plain: ByteArray,
        sender: ParentsSeal.Sender,
        nonce: ByteArray,
        signer: Signer,
    ): ByteArray {
        requireProtocol(plain.size <= MAX_BYTES - MAX_OVERHEAD) { "segment is too large" }
        val aad = info.aad(B64u.encode(sender.epk))
        val sealed = AesGcm.seal(sender.key, nonce, aad.toByteArray(), plain)
        val sig = signer.sign(signedString(aad, nonce, sealed).toByteArray())
        val sigLength = byteArrayOf((sig.size ushr 8).toByte(), sig.size.toByte())
        return MAGIC + sender.epk + nonce + sigLength + sig + sealed
    }

    class Kept(val frame: ByteArray, val contentKey: ByteArray)

    /**
     * Like [seal], but also returns the key, so that the phone that recorded the segment can send it again
     * under another number if the relay asks. Keep the key only in wrapped form, and only until then.
     */
    fun sealKeepingKey(info: MediaSegmentInfo, plain: ByteArray, parentsPub: PublicKey, signer: Signer): Kept {
        val sender = ParentsSeal.Sender(parentsPub)
        return Kept(seal(info, plain, sender, AesGcm.newNonce(), signer), sender.key)
    }

    /** Opens a frame this phone made, with the key from [sealKeepingKey]. Its signature is not checked. */
    fun reopen(info: MediaSegmentInfo, frame: ByteArray, contentKey: ByteArray): ByteArray {
        val parts = Parts(frame)
        return AesGcm.open(contentKey, parts.nonce, info.aad(B64u.encode(parts.epk)).toByteArray(), parts.sealed)
    }

    /** Verifies that [signPub]'s phone recorded this exact segment, then decrypts it. */
    fun open(info: MediaSegmentInfo, frame: ByteArray, parents: ParentsKey, signPub: PublicKey): ByteArray {
        val parts = Parts(frame)
        val aad = info.aad(B64u.encode(parts.epk))
        if (!Signatures.verify(signPub, signedString(aad, parts.nonce, parts.sealed).toByteArray(), parts.sig)) {
            throw ProtocolException("segment signature is wrong")
        }
        val private = parents.private ?: throw KeyUnavailableException(SealKey.P)
        return AesGcm.open(ParentsSeal.receiverKey(private, parents.public, parts.epk), parts.nonce, aad.toByteArray(), parts.sealed)
    }

    private class Parts(frame: ByteArray) {
        val epk: ByteArray
        val nonce: ByteArray
        val sig: ByteArray
        val sealed: ByteArray

        init {
            requireProtocol(frame.size in SIG_AT..MAX_BYTES) { "segment has an impossible size" }
            requireProtocol(frame.copyOf(MAGIC.size).contentEquals(MAGIC)) { "segment has an unknown format" }
            epk = frame.copyOfRange(MAGIC.size, NONCE_AT)
            nonce = frame.copyOfRange(NONCE_AT, SIG_LENGTH_AT)
            val sigLength = (frame[SIG_LENGTH_AT].toInt() and 0xff shl 8) or (frame[SIG_LENGTH_AT + 1].toInt() and 0xff)
            val sealedAt = SIG_AT + sigLength
            requireProtocol(sealedAt + AesGcm.TAG_BYTES <= frame.size) { "segment is cut short" }
            sig = frame.copyOfRange(SIG_AT, sealedAt)
            sealed = frame.copyOfRange(sealedAt, frame.size)
        }
    }

    private fun signedString(aad: String, nonce: ByteArray, sealed: ByteArray): String =
        "$aad\n${B64u.encode(nonce)}\n${B64u.encode(sha256(sealed))}"
}
