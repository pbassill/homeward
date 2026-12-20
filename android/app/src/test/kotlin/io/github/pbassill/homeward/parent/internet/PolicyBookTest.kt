package io.github.pbassill.homeward.parent.internet

import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.contract.fakes.FakePeerStates
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two real books, as on two parents' phones, with messages carried between them by hand. */
class PolicyBookTest {
    private val peers = listOf(
        Peer(Ids.random(), Role.PARENT, "Parent 1"),
        Peer(Ids.random(), Role.PARENT, "Parent 2"),
    ).sortedBy { it.id }
    private val child = Peer(Ids.random(), Role.CHILD, "Child 1")

    private inner class Parent(val self: Peer) {
        val stores = FakeStores()
        val link = FakeLink()
        val phones = FakePeerStates()
        private val family = FakeFamily(FamilyInfo("family", self, peers - self + child, 3, "https://relay.example.org"))
        val book = PolicyBook(stores, family, link, phones, FakeClock())
        private var read = 0

        /** What this phone has sent to the other parent since the last time. */
        fun copies(): List<Payload.PolicyCopy> =
            link.sent.drop(read).also { read = link.sent.size }
                .filter { it.to == Address.PARENTS }.map { it.payload as Payload.PolicyCopy }

        suspend fun receive(copies: List<Payload.PolicyCopy>, from: Parent) = copies.forEach {
            book.receive(Incoming(Ids.random(), from.self, Address.PARENTS, 1, 1, it))
        }

        suspend fun edit(change: (Policy) -> Policy): SaveResult =
            book.current(child.id).let { book.save(child.id, it, change(it)) }

        fun sentToChild(): List<Policy> = link.sent.filter { it.to == child.id }.map { (it.payload as Payload.SetPolicy).policy }
    }

    /** Ties go to the smaller id, which is [first]. */
    private val first = Parent(peers[0])
    private val second = Parent(peers[1])
    private val now = 1_760_000_000_000

    /** Carries messages both ways until neither phone has anything to say. */
    private suspend fun settle() = repeat(5) {
        val (a, b) = first.copies() to second.copies()
        second.receive(a, first)
        first.receive(b, second)
    }

    @Test
    fun `a change goes to the child and to the other parent`() = runTest {
        assertEquals(SaveResult.Saved(1, shared = true), first.edit { it.copy(strictDns = true) })
        assertEquals(1L, first.sentToChild().single().version)
        settle()
        assertTrue(second.book.current(child.id).strictDns)
        assertEquals(SaveResult.Saved(2, shared = true), second.edit { it.copy(allowDomains = listOf("example.org")) })
    }

    @Test
    fun `two parents saving at once lose nothing and agree in the end`() = runTest {
        first.edit { it.copy(allowDomains = listOf("a.example")) }
        second.edit { it.copy(allowDomains = listOf("b.example")) }
        settle()
        val agreed = first.book.current(child.id)
        assertEquals(agreed, second.book.current(child.id))
        assertEquals(setOf("a.example", "b.example"), agreed.allowDomains.toSet())
        // The child must get the merged rules under a number above both.
        assertEquals(2L, agreed.version)
        assertEquals(agreed, (first.sentToChild() + second.sentToChild()).maxBy { it.version })
        assertTrue(second.book.rules.value.getValue(child.id).overruled(now).isEmpty())
    }

    @Test
    fun `when both change the same thing at once the loser is told and can put it back`() = runTest {
        first.edit { it.copy(blockUntil = now + 1_000) }
        second.edit { it.copy(blockUntil = now + 2_000) }
        settle()
        assertEquals(now + 1_000, second.book.current(child.id).blockUntil)
        assertEquals(setOf(Section.PAUSE), second.book.rules.value.getValue(child.id).overruled(now))
        assertTrue(first.book.rules.value.getValue(child.id).overruled(now).isEmpty())

        assertTrue(second.book.putBack(child.id) is SaveResult.Saved)
        settle()
        assertEquals(now + 2_000, first.book.current(child.id).blockUntil)
        assertEquals(now + 2_000, second.book.current(child.id).blockUntil)
        assertTrue(second.book.rules.value.getValue(child.id).overruled(now).isEmpty())
        assertEquals("the first parent is told in turn", setOf(Section.PAUSE), first.book.rules.value.getValue(child.id).overruled(now))
    }

    @Test
    fun `a newer version that leaves my change out is reported until I accept it`() = runTest {
        second.edit { it.copy(strictDns = true) }
        // The other phone was offline and had edited twice without knowing.
        first.edit { it.copy(categories = listOf("news")) }
        first.edit { it.copy(categories = listOf("news", "maps")) }
        second.receive(first.copies(), first)
        assertFalse(second.book.current(child.id).strictDns)
        assertEquals(setOf(Section.STRICT), second.book.rules.value.getValue(child.id).overruled(now))
        second.book.acceptTheirs(child.id)
        assertTrue(second.book.rules.value.getValue(child.id).overruled(now).isEmpty())
    }

    @Test
    fun `a pause that has run out is not worth a warning`() = runTest {
        second.edit { it.copy(blockUntil = now + 1_000) }
        first.edit { it.copy(strictDns = true) }
        first.edit { it.copy(strictDns = false) }
        second.receive(first.copies(), first)
        val rules = second.book.rules.value.getValue(child.id)
        assertEquals(setOf(Section.PAUSE), rules.overruled(now))
        assertTrue(rules.overruled(now + 1_000).isEmpty())
    }

    @Test
    fun `an open editor does not overwrite what arrived meanwhile`() = runTest {
        val opened = first.book.current(child.id)
        second.edit { it.copy(blockUntil = 50, allowDomains = listOf("b.example")) }
        settle()
        assertEquals(
            SaveResult.Conflict(setOf(Section.PAUSE), second.self.id),
            first.book.save(child.id, opened, opened.copy(blockUntil = 70)),
        )
        assertTrue(first.sentToChild().isEmpty())

        assertTrue(first.book.save(child.id, opened, opened.copy(blockUntil = 70), replace = true) is SaveResult.Saved)
        assertEquals(70L, first.book.current(child.id).blockUntil)
        assertEquals(listOf("b.example"), first.book.current(child.id).allowDomains)
    }

    @Test
    fun `every change is reported when a higher number leaves out several`() = runTest {
        second.edit { it.copy(strictDns = true) }
        second.edit { it.copy(allowDomains = listOf("b.example")) }
        // The first parent knows the number from the child, and has not been sent the rules themselves yet.
        val status = PhoneStatus(1, 2, FilterState.ON, emptyList(), 50, "1")
        first.phones.states.value = mapOf(child.id to PeerState(1, status, 1))
        assertTrue(first.book.startOver(child.id))
        assertEquals(SaveResult.Saved(3, shared = true), first.edit { it.copy(categories = listOf("news")) })
        second.receive(first.copies(), first)
        val lost = second.book.rules.value.getValue(child.id).overruled(now)
        assertEquals(setOf(Section.STRICT, Section.EXTRA_SITES), lost)
        second.book.putBack(child.id)
        val rules = second.book.current(child.id)
        assertEquals(listOf(true, listOf("b.example"), listOf("news")), listOf(rules.strictDns, rules.allowDomains, rules.categories))
    }

    @Test
    fun `simultaneous edits made several times over are all kept`() = runTest {
        first.edit { it.copy(strictDns = true) }
        second.edit { it.copy(categories = listOf("news")) }
        second.edit { it.copy(categories = listOf("news", "maps")) }
        settle()
        val rules = first.book.current(child.id)
        assertEquals(rules, second.book.current(child.id))
        assertTrue(rules.strictDns)
        assertEquals(setOf("news", "maps"), rules.categories.toSet())
    }

    @Test
    fun `undoing my own change is not reported as lost`() = runTest {
        first.edit { it.copy(strictDns = true) }
        first.edit { it.copy(strictDns = false) }
        assertTrue(first.book.rules.value.getValue(child.id).overruled(now).isEmpty())
    }

    @Test
    fun `old and repeated copies change nothing`() = runTest {
        second.edit { it.copy(strictDns = true) }
        val old = second.copies()
        second.edit { it.copy(strictDns = false) }
        val new = second.copies()
        first.receive(new + old + new, second)
        assertEquals(2L, first.book.current(child.id).version)
        assertTrue(first.link.sent.isEmpty())
    }

    @Test
    fun `a number above what the child has applied is used even on a new phone`() = runTest {
        val status = PhoneStatus(1, 41, FilterState.ON, emptyList(), 50, "1")
        first.phones.states.value = mapOf(child.id to PeerState(1, status, 1))
        assertTrue(first.book.startOver(child.id))
        assertEquals(SaveResult.Saved(42, shared = true), first.edit { it.copy(strictDns = true) })
    }

    @Test
    fun `rules that this phone has not seen are not replaced by accident`() = runTest {
        second.edit { it.copy(allowDomains = listOf("b.example")) }
        val copies = second.copies()
        val status = PhoneStatus(1, 1, FilterState.ON, emptyList(), 50, "1")
        first.phones.states.value = mapOf(child.id to PeerState(1, status, 1))
        assertTrue(first.book.isBehind(child.id))
        assertEquals(SaveResult.NotArrived, first.edit { it.copy(strictDns = true) })
        assertTrue("nothing is sent", first.link.sent.isEmpty())

        first.receive(copies, second)
        assertFalse(first.book.isBehind(child.id))
        assertEquals(SaveResult.Saved(2, shared = true), first.edit { it.copy(strictDns = true) })
        assertEquals(listOf("b.example"), first.book.current(child.id).allowDomains)

        // Starting over counts only for the rules that the parent was told about.
        first.phones.states.value = mapOf(child.id to PeerState(1, status.copy(policyVersion = 3), 1))
        assertTrue(first.book.startOver(child.id))
        assertFalse(first.book.isBehind(child.id))
        first.phones.states.value = mapOf(child.id to PeerState(1, status.copy(policyVersion = 4), 1))
        assertEquals(SaveResult.NotArrived, first.edit { it.copy(strictDns = false) })
    }

    @Test
    fun `when a parent comes or goes, everything is sent again in this phone's name`() = runTest {
        first.edit { it.copy(strictDns = true) }
        val rules = first.copies().single()
        val sent = first.sentToChild().size
        first.book.sendAgain()
        assertEquals("the same rules under the same number", listOf(rules), first.copies())
        assertEquals("the child may have lost them with the phone that sent them", sent + 1, first.sentToChild().size)
        assertEquals(1L, first.sentToChild().last().version)

        val status = PhoneStatus(1, 1, FilterState.ON, emptyList(), 50, "1")
        first.phones.states.value = mapOf(child.id to PeerState(1, status, 1))
        first.book.sendAgain()
        assertEquals("the child has them", sent + 1, first.sentToChild().size)

        second.receive(listOf(rules, rules), first)
        assertEquals(1L, second.book.current(child.id).version)
    }

    @Test
    fun `an absurd number from a child is not believed`() = runTest {
        val status = PhoneStatus(1, Long.MAX_VALUE, FilterState.ON, emptyList(), 50, "1")
        first.phones.states.value = mapOf(child.id to PeerState(1, status, 1))
        assertEquals(SaveResult.Saved(1, shared = true), first.edit { it.copy(strictDns = true) })
    }

    @Test
    fun `a failure to send leaves everything as it was`() = runTest {
        first.link.failure = IllegalStateException("not unlocked yet")
        assertEquals(SaveResult.Failed, first.edit { it.copy(strictDns = true) })
        assertFalse(first.book.current(child.id).strictDns)
        first.link.failure = null
        assertTrue(first.edit { it.copy(strictDns = true) } is SaveResult.Saved)
    }

    @Test
    fun `nothing is saved before the first unlock`() = runTest {
        first.stores.unlocked = false
        assertEquals(SaveResult.Failed, first.edit { it.copy(strictDns = true) })
        assertTrue(first.link.sent.isEmpty())
    }

    @Test
    fun `a copy that cannot be saved is offered again`() {
        assertThrows(IllegalStateException::class.java) {
            runTest {
                second.edit { it.copy(strictDns = true) }
                first.stores.full = true
                first.receive(second.copies(), second)
            }
        }
    }

    @Test
    fun `rules the child must not get are refused`() = runTest {
        assertEquals(SaveResult.Invalid(RulesProblem.BAD_NUMBER), first.edit { it.copy(sosSms = listOf("07700900123")) })
        assertEquals(SaveResult.Invalid(RulesProblem.NOT_VALID), first.edit { it.copy(tz = "Nowhere/Town") })
        assertEquals(
            SaveResult.Invalid(RulesProblem.TOO_MANY_SITES),
            first.edit { it.copy(allowDomains = (1..1_100).map { n -> "site$n.example" }) },
        )
        assertTrue(first.link.sent.isEmpty())
    }
}
