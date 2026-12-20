package io.github.pbassill.homeward.core.crypto

import java.security.KeyPair
import java.security.PrivateKey
import java.security.PublicKey

/** Key derivation for sealing to the parents' key pair `P` (PROTOCOL 3.2). */
object ParentsSeal {
    private val INFO = "homeward-p-v1".toByteArray()

    class Sender(parentsPub: PublicKey, ephemeral: KeyPair = P256.generate()) {
        val epk: ByteArray = P256.encodePublic(ephemeral.public)
        val key: ByteArray = derive(P256.agree(ephemeral.private, parentsPub), epk, parentsPub)
    }

    /** [epk] must already have been checked to be on the curve, which [P256.decodePublic] does. */
    fun receiverKey(parentsPriv: PrivateKey, parentsPub: PublicKey, epk: ByteArray): ByteArray =
        derive(P256.agree(parentsPriv, P256.decodePublic(epk)), epk, parentsPub)

    private fun derive(z: ByteArray, epk: ByteArray, parentsPub: PublicKey): ByteArray =
        hkdfSha256(ikm = z, salt = epk + P256.encodePublic(parentsPub), info = INFO, length = AesGcm.KEY_BYTES)
}
