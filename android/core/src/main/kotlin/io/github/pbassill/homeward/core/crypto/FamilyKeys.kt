package io.github.pbassill.homeward.core.crypto

import io.github.pbassill.homeward.core.requireProtocol
import java.security.PrivateKey
import java.security.PublicKey

/** The parents' public key, and the private half on parent phones only. */
class ParentsKey(val public: PublicKey, val private: PrivateKey? = null)

/**
 * The content keys a phone can use right now. [familyKey] and the private half of [parents] are
 * null before the first unlock after a reboot, and the private half is always null on a child phone.
 */
class ContentKeys(val familyKey: ByteArray?, val parents: ParentsKey) {
    init {
        requireProtocol(familyKey == null || familyKey.size == AesGcm.KEY_BYTES) { "family key has the wrong length" }
    }

    /** Never print key material, whatever ends up in a log. */
    override fun toString(): String = "ContentKeys(family=${familyKey != null}, parentsPrivate=${parents.private != null})"
}
