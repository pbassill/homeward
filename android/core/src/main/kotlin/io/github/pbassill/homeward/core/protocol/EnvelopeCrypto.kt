package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsSeal
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.requireProtocol
import java.security.PublicKey

/** The part of an envelope the sender chooses. */
data class Header(
    val family: String,
    val from: String,
    val to: String,
    val retain: String,
    val ts: Long,
    val id: String = Ids.random(),
)

/** The content key for an envelope exists, but this phone cannot use it yet (or, for a child, ever). */
class KeyUnavailableException(val key: SealKey) : Exception("no ${key.name} key available")

object EnvelopeCrypto {
    fun sealWithFamilyKey(header: Header, plain: ByteArray, familyKey: ByteArray, signer: Signer): Envelope =
        seal(header, SealKey.F, "", familyKey, AesGcm.newNonce(), plain, signer)

    fun sealToParents(header: Header, plain: ByteArray, parentsPub: PublicKey, signer: Signer): Envelope =
        sealToParents(header, plain, ParentsSeal.Sender(parentsPub), AesGcm.newNonce(), signer)

    internal fun sealToParents(
        header: Header,
        plain: ByteArray,
        sender: ParentsSeal.Sender,
        nonce: ByteArray,
        signer: Signer,
    ): Envelope = seal(header, SealKey.P, B64u.encode(sender.epk), sender.key, nonce, plain, signer)

    internal fun seal(
        header: Header,
        sealKey: SealKey,
        epk: String,
        contentKey: ByteArray,
        nonce: ByteArray,
        plain: ByteArray,
        signer: Signer,
    ): Envelope {
        val draft = Envelope(
            v = Envelope.VERSION,
            id = header.id,
            family = header.family,
            from = header.from,
            to = header.to,
            retain = header.retain,
            ts = header.ts,
            key = sealKey.name,
            epk = epk,
            nonce = B64u.encode(nonce),
            ct = "",
            sig = "",
        )
        val sealed = draft.copy(ct = B64u.encode(AesGcm.seal(contentKey, nonce, draft.header().toByteArray(), plain)))
        val signed = sealed.copy(sig = B64u.encode(signer.sign(sealed.signedString().toByteArray())))
        signed.validate()
        return signed
    }

    fun verify(envelope: Envelope, signPub: PublicKey): Boolean {
        val signature = B64u.decode(envelope.sig) ?: return false
        val text = try {
            envelope.signedString()
        } catch (_: ProtocolException) {
            return false
        }
        return Signatures.verify(signPub, text.toByteArray(), signature)
    }

    /**
     * Decrypts. Throws [KeyUnavailableException] if the key is not usable yet, which the caller
     * must treat as "try again later", and [ProtocolException] if the envelope can never be opened.
     */
    fun open(envelope: Envelope, keys: ContentKeys): ByteArray {
        envelope.validate()
        val contentKey = when (SealKey.valueOf(envelope.key)) {
            SealKey.F -> keys.familyKey ?: throw KeyUnavailableException(SealKey.F)
            SealKey.P -> {
                val private = keys.parents.private ?: throw KeyUnavailableException(SealKey.P)
                ParentsSeal.receiverKey(private, keys.parents.public, P256.encodePublic(P256.decodePublic(envelope.epk)))
            }
        }
        val nonce = B64u.decode(envelope.nonce)
        val sealed = B64u.decode(envelope.ct)
        requireProtocol(nonce != null && sealed != null) { "envelope is not base64url" }
        return AesGcm.open(contentKey, nonce!!, envelope.header().toByteArray(), sealed!!)
    }
}
