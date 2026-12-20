package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.encoding.B64u

/** Display names are sealed with the family key, because the relay has no need for them. */
object DeviceName {
    data class Sealed(val nonce: String, val ct: String)

    fun seal(name: String, family: String, device: String, familyKey: ByteArray): Sealed {
        val nonce = AesGcm.newNonce()
        return Sealed(B64u.encode(nonce), B64u.encode(AesGcm.seal(familyKey, nonce, aad(family, device), name.toByteArray())))
    }

    fun open(device: RosterDevice, family: String, familyKey: ByteArray): String {
        val nonce = B64u.decode(device.nameNonce) ?: throw ProtocolException("name nonce is not base64url")
        val sealed = B64u.decode(device.nameCt) ?: throw ProtocolException("name is not base64url")
        return AesGcm.open(familyKey, nonce, aad(family, device.id), sealed).decodeToString()
    }

    private fun aad(family: String, device: String) = canonical("homeward-name-v1", family, device).toByteArray()
}
