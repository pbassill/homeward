package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.crypto.PrivateKeySigner
import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids

class TestPhone(val role: Role, val id: String = Ids.random()) {
    private val pair = P256.generate()
    val signPub: String = B64u.encode(P256.encodePublic(pair.public))
    val publicKey = pair.public
    val signer = PrivateKeySigner(pair.private)

    fun listed(family: String, familyKey: ByteArray, name: String = "Phone"): RosterDevice {
        val sealed = DeviceName.seal(name, family, id, familyKey)
        return RosterDevice(id, role, signPub, sealed.nonce, sealed.ct)
    }
}

class TestFamily {
    val id = Ids.random()
    val familyKey = randomBytes(32)
    val parentsPair = P256.generate()
    val parent1 = TestPhone(Role.PARENT)
    val parent2 = TestPhone(Role.PARENT)
    val child1 = TestPhone(Role.CHILD)
    val child2 = TestPhone(Role.CHILD)
    val parentKeys = ContentKeys(familyKey, ParentsKey(parentsPair.public, parentsPair.private))
    val childKeys = ContentKeys(familyKey, ParentsKey(parentsPair.public))

    fun roster(version: Long = 1, phones: List<TestPhone> = listOf(parent1, parent2, child1, child2)) =
        Roster(1, id, version, 1_760_000_000_000, phones.map { it.listed(id, familyKey) })

    fun header(from: TestPhone, to: String, retain: String = Retain.QUEUE) = Header(id, from.id, to, retain, 1_760_000_000_000)
}
