package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.assertRefused
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.encoding.HomewardJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvelopeTest {
    private val family = TestFamily()
    private val text = "hello".toByteArray()

    private fun toParents() =
        EnvelopeCrypto.sealToParents(family.header(family.child1, Address.PARENTS), text, family.parentsPair.public, family.child1.signer)

    private fun toAll() =
        EnvelopeCrypto.sealWithFamilyKey(family.header(family.parent1, Address.ALL), text, family.familyKey, family.parent1.signer)

    @Test
    fun `survives JSON, ignoring members it does not know`() {
        val json = HomewardJson.encodeToString(Envelope.serializer(), toAll())
        val read = HomewardJson.decodeFromString(Envelope.serializer(), json.replaceFirst("{", "{\"new\":[1],"))
        assertTrue(EnvelopeCrypto.verify(read, family.parent1.publicKey))
        assertEquals("hello", EnvelopeCrypto.open(read, family.childKeys).decodeToString())
    }

    @Test
    fun `a child phone cannot open what children send`() {
        val sealed = toParents()
        assertEquals("hello", EnvelopeCrypto.open(sealed, family.parentKeys).decodeToString())
        assertThrows(KeyUnavailableException::class.java) { EnvelopeCrypto.open(sealed, family.childKeys) }
    }

    @Test
    fun `a missing family key means later, not never`() {
        val locked = ContentKeys(null, family.childKeys.parents)
        assertThrows(KeyUnavailableException::class.java) { EnvelopeCrypto.open(toAll(), locked) }
    }

    @Test
    fun `two seals of the same text differ`() {
        val first = toParents()
        val second = toParents()
        assertFalse(first.epk == second.epk || first.nonce == second.nonce || first.ct == second.ct || first.id == second.id)
    }

    @Test
    fun `refuses broken fields`() {
        val good = toParents()
        good.validate()
        val broken = mapOf(
            "version" to good.copy(v = 2),
            "addressee" to good.copy(to = "everyone"),
            "retain" to good.copy(retain = "forever"),
            "slot" to good.copy(retain = "latest:Bad Slot"),
            "long slot" to good.copy(retain = "latest:" + "a".repeat(65)),
            "time" to good.copy(ts = -1),
            "key" to good.copy(key = "X"),
            "epk with F" to good.copy(key = "F"),
            "no epk with P" to good.copy(epk = ""),
            "nonce" to good.copy(nonce = "AAAA"),
            "ct" to good.copy(ct = "AAAA"),
            "sig" to good.copy(sig = ""),
        )
        broken.forEach { (name, envelope) -> assertRefused(name) { envelope.validate() } }
    }

    @Test
    fun `refuses to make an envelope that is too large`() {
        val header = family.header(family.parent1, Address.ALL)
        val largest = ByteArray(Envelope.MAX_CT_BYTES - 16)
        EnvelopeCrypto.sealWithFamilyKey(header, largest, family.familyKey, family.parent1.signer)
        assertRefused { EnvelopeCrypto.sealWithFamilyKey(header, largest + 0, family.familyKey, family.parent1.signer) }
    }

    @Test
    fun `addresses cover the right phones`() {
        val id = family.child1.id
        assertTrue(Address.covers("all", id, Role.CHILD) && Address.covers("children", id, Role.CHILD) && Address.covers(id, id, Role.CHILD))
        assertFalse(Address.covers("parents", id, Role.CHILD) || Address.covers(family.child2.id, id, Role.CHILD))
        assertTrue(Address.covers("parents", id, Role.PARENT))
        assertFalse(Address.covers("children", id, Role.PARENT))
    }
}
