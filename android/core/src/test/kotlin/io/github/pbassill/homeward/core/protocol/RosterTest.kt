package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.assertRefused
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RosterTest {
    private val family = TestFamily()
    private val first = Rosters.sign(family.roster(), family.parent1.id, family.parent1.signer)
    private val held = Rosters.verifyFirst(first, family.id, family.parent1.id, family.parent1.signPub)

    @Test
    fun `names open with the family key only`() {
        val named = family.child1.listed(family.id, family.familyKey, "Child 1")
        assertEquals("Child 1", DeviceName.open(named, family.id, family.familyKey))
        assertRefused { DeviceName.open(named, family.id, ByteArray(32)) }
        assertRefused("name moved to another phone") {
            DeviceName.open(named.copy(id = family.child2.id), family.id, family.familyKey)
        }
    }

    @Test
    fun `the first roster must come from the phone that showed the code`() {
        assertRefused("another issuer") { Rosters.verifyFirst(first, family.id, family.parent2.id, family.parent2.signPub) }
        assertRefused("another family") { Rosters.verifyFirst(first, TestFamily().id, family.parent1.id, family.parent1.signPub) }
        val byChild = Rosters.sign(family.roster(), family.child1.id, family.child1.signer)
        assertRefused("a child") { Rosters.verifyFirst(byChild, family.id, family.child1.id, family.child1.signPub) }
        val without = Rosters.sign(family.roster(phones = listOf(family.parent2)), family.parent1.id, family.parent1.signer)
        assertRefused("issuer not listed") { Rosters.verifyFirst(without, family.id, family.parent1.id, family.parent1.signPub) }
    }

    @Test
    fun `either parent can remove a phone`() {
        val smaller = family.roster(version = 2, phones = listOf(family.parent1, family.parent2, family.child1))
        val next = Rosters.verifyNext(held, Rosters.sign(smaller, family.parent2.id, family.parent2.signer))
        assertNull(next.device(family.child2.id))
    }

    @Test
    fun `a removed parent loses its say`() {
        val without = Rosters.verifyNext(
            held, Rosters.sign(family.roster(2, listOf(family.parent1, family.child1)), family.parent1.id, family.parent1.signer),
        )
        assertRefused { Rosters.verifyNext(without, Rosters.sign(family.roster(3), family.parent2.id, family.parent2.signer)) }
    }

    @Test
    fun `limits are enforced`() {
        val many = List(16) { TestPhone(Role.CHILD) } + family.parent1
        assertRefused("too many") { Rosters.sign(family.roster(phones = many), family.parent1.id, family.parent1.signer) }
        assertRefused("no parent") { Rosters.sign(family.roster(phones = listOf(family.child1)), family.parent1.id, family.parent1.signer) }
        assertRefused("same phone twice") {
            Rosters.sign(family.roster(phones = listOf(family.parent1, family.parent1)), family.parent1.id, family.parent1.signer)
        }
        assertRefused("version 0") { Rosters.sign(family.roster(version = 0), family.parent1.id, family.parent1.signer) }
    }

    @Test
    fun `nonsense bodies are refused`() {
        for (body in listOf("", "!!", "e30", "bnVsbA", "_w")) {
            assertRefused(body) { Rosters.verifyNext(held, first.copy(body = body)) }
        }
    }
}
