package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.TestPhone
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.Receipt
import io.github.pbassill.homeward.contract.Stopping
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.core.protocol.SosNow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {
    private val family = TestFamily()
    private val clock = FakeClock()
    private val link = FakeLink()
    private val stores = FakeStores()
    private val sosId = Ids.random()

    private fun loc(at: Long) = Loc(51.5, -0.1, 5.0, at = at, src = "gps", battery = 50)

    private suspend fun Map<PayloadType, PayloadHandler>.receive(from: TestPhone, payload: Payload, at: Long = 5, id: String = Ids.random()): String {
        getValue(payload.type).handle(Incoming(id, Peer(from.id, from.role, null), Address.PARENTS, at, at, payload))
        return id
    }

    private suspend fun TestScope.messages(phone: TestPhone) =
        MessageLog(stores, family.store(phone, backgroundScope, stores), clock) { link }

    private suspend fun TestScope.alerts(phone: TestPhone) =
        AlertLog(stores, family.store(phone, backgroundScope, stores), clock) { link }

    @Test
    fun `a message is acknowledged when saved and again when seen`() = runTest {
        val log = messages(family.child1)
        val id = log.handlers.receive(family.parent1, Payload.Broadcast("Home by six", urgent = true))
        log.handlers.receive(family.parent1, Payload.Broadcast("Home by six", urgent = true), id = id)
        assertEquals(1, log.messages.value.size)
        assertEquals(Payload.BroadcastAck(id, seen = false), link.payloads.first())
        log.markSeen(id)
        log.markSeen(id)
        assertEquals(1, link.payloads.count { it == Payload.BroadcastAck(id, seen = true) })
        assertTrue(log.messages.value.single().seenHere)
    }

    @Test
    fun `a message that cannot be saved is not acknowledged`() = runTest {
        val log = messages(family.child1)
        stores.full = true
        val failure = runCatching { log.handlers.receive(family.parent1, Payload.Broadcast("Home by six")) }
        assertTrue(failure.isFailure)
        assertTrue(link.sent.isEmpty())
    }

    @Test
    fun `receipts add up, in any order`() = runTest {
        val log = messages(family.parent1)
        val id = log.send("Home by six", false, Address.CHILDREN).id
        log.handlers.receive(family.child1, Payload.BroadcastAck(id, seen = false), at = 10)
        log.handlers.receive(family.child1, Payload.BroadcastAck(id, seen = true), at = 20)
        log.handlers.receive(family.child2, Payload.BroadcastAck(id, seen = true), at = 30)
        log.handlers.receive(family.child2, Payload.BroadcastAck(id, seen = false), at = 40)
        val receipts = log.messages.value.single().receipts
        assertEquals(Receipt(10, 20), receipts[family.child1.id])
        assertEquals(Receipt(30, 30), receipts[family.child2.id])
    }

    @Test
    fun `an alert exists even if its first message is late`() = runTest {
        val log = alerts(family.parent1)
        log.handlers.receive(family.child1, Payload.SosLocation(sosId, loc(20)), at = 100)
        val early = log.alerts.value.single()
        assertNull(early.startedAt)
        assertTrue(early.isActive)
        assertFalse(early.drill)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, loc(10), drill = true), at = 200)
        val alert = log.alerts.value.single()
        assertEquals(10L, alert.startedAt)
        assertTrue(alert.drill)
        assertEquals(listOf(10L, 20L), alert.locations.map { it.at })
        assertEquals(100L, alert.receivedAt)
    }

    @Test
    fun `I am OK does not end an SOS, and a parent's end does`() = runTest {
        val log = alerts(family.parent1)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false))
        log.handlers.receive(family.child1, Payload.SosSafe(sosId), at = 30)
        assertTrue(log.alerts.value.single().isActive)
        assertEquals(30L, log.alerts.value.single().safeAt)
        log.handlers.receive(family.parent2, Payload.SosSeen(sosId))
        assertEquals(setOf(family.parent2.id), log.alerts.value.single().seenBy)
        log.end(sosId)
        assertFalse(log.alerts.value.single().isActive)
        // The child's answer counts only if the relay gets it after the parents' copy, so that one has to go first.
        assertEquals(listOf(Address.PARENTS, family.child1.id), link.sent.map { it.to })
    }

    @Test
    fun `one child cannot touch another's alert`() = runTest {
        val log = alerts(family.parent1)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false))
        log.handlers.receive(family.child2, Payload.SosSafe(sosId))
        assertNull(log.alerts.value.single { it.child == family.child1.id }.safeAt)
    }

    private fun status(at: Long, sos: SosNow?) =
        Payload.Status(PhoneStatus(at, policyVersion = 0, filter = FilterState.ON, problems = emptyList(), battery = 50, appVersion = "1", sos = sos))

    @Test
    fun `an SOS is over only when the child's phone says that it has stopped`() = runTest {
        val log = alerts(family.parent1)
        fun stopping() = log.alerts.value.single().stopping
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false), at = 1_000)
        assertEquals(Stopping.NOT_ASKED, stopping())
        log.handlers.receive(family.child1, status(20, SosNow(sosId, drill = false)), at = 2_000)
        log.handlers.receive(family.parent2, Payload.SosEnd(sosId, 30), at = 10_000)
        assertEquals("what it said before the end does not count", Stopping.WAITING, stopping())
        log.handlers.receive(family.child1, status(40, SosNow(sosId, drill = false)), at = 20_000)
        assertEquals(Stopping.STILL_RECORDING, stopping())
        log.endAgain(sosId)
        assertEquals(listOf(FakeLink.Sent(link.sent.single().id, Payload.SosEnd(sosId, 30), family.child1.id)), link.sent)
        log.handlers.receive(family.child1, status(50, null), at = 30_000)
        assertEquals(Stopping.CONFIRMED, stopping())
        log.handlers.receive(family.child1, Payload.SosLocation(sosId, loc(60)), at = 40_000)
        assertEquals("a place sent after that shows that it goes on", Stopping.STILL_RECORDING, stopping())
    }

    @Test
    fun `a status never ends a real SOS, but it does end practice`() = runTest {
        val log = alerts(family.parent1)
        val drill = Ids.random()
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false), at = 1_000)
        log.handlers.receive(family.child2, Payload.SosStart(drill, 10, null, true), at = 1_000)
        log.handlers.receive(family.child1, status(20, null), at = 2_000)
        log.handlers.receive(family.child2, status(5, null), at = 2_000)
        fun alert(id: String) = log.alerts.value.single { it.sosId == id }
        assertTrue(alert(sosId).isActive)
        assertTrue("that was written before the practice began", alert(drill).isActive)
        log.handlers.receive(family.child2, status(400, null), at = 3_000)
        assertFalse(alert(drill).isActive)
        assertEquals(family.child2.id, alert(drill).endedBy)
        assertEquals(Stopping.CONFIRMED, alert(drill).stopping)
    }

    @Test
    fun `ending an SOS ends every earlier one from that child, and no other`() = runTest {
        val log = alerts(family.parent1)
        val (second, later, others) = List(3) { Ids.random() }
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false), at = 1_000)
        log.handlers.receive(family.child1, Payload.SosStart(second, 20, null, false), at = 2_000)
        log.handlers.receive(family.child1, Payload.SosStart(later, 30, null, false), at = 3_000)
        log.handlers.receive(family.child2, Payload.SosStart(others, 10, null, false), at = 1_000)
        log.end(second)
        assertEquals(setOf(later, others), log.alerts.value.filter { it.isActive }.mapTo(HashSet()) { it.sosId })
        val ends = link.sent.mapTo(HashSet()) { (it.payload as Payload.SosEnd).sosId to it.to }
        assertEquals(setOf(second, sosId).flatMapTo(HashSet()) { listOf(it to family.child1.id, it to Address.PARENTS) }, ends)
    }

    @Test
    fun `recent ends are shared again for a parent who joins`() = runTest {
        val log = alerts(family.parent1)
        val (old, open) = List(2) { Ids.random() }
        val day = 24 * 60 * 60_000L
        clock.wall = 100 * day
        log.handlers.receive(family.child1, Payload.SosStart(old, 10, null, false), at = 60 * day)
        log.handlers.receive(family.parent2, Payload.SosEnd(old, 11), at = 60 * day)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false), at = 90 * day)
        log.handlers.receive(family.parent2, Payload.SosEnd(sosId, 11), at = 90 * day)
        log.handlers.receive(family.child1, Payload.SosStart(open, 10, null, false), at = 99 * day)
        log.shareEnds()
        assertEquals(listOf<Payload>(Payload.SosEnd(sosId, 11)), link.payloads)
        assertEquals(Address.PARENTS, link.sent.single().to)
    }

    @Test
    fun `when the child's clock goes back, the place that arrives last is the latest`() = runTest {
        val log = alerts(family.parent1)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10_000_000, loc(9_000_000), false), at = 10_000_000)
        log.handlers.receive(family.child1, Payload.SosLocation(sosId, loc(10_005_000)), at = 10_006_000)
        fun latest() = checkNotNull(log.alerts.value.single().latest)
        assertEquals(10_005_000L, latest().loc.at)
        log.handlers.receive(family.child1, Payload.SosLocation(sosId, loc(10_003_000)), at = 10_006_100)
        assertEquals("two that changed places on the way", 10_005_000L, latest().loc.at)
        log.handlers.receive(family.child1, Payload.SosLocation(sosId, loc(1_000_000)), at = 10_010_000)
        assertEquals(1_000_000L, latest().loc.at)
        assertTrue("and both times are shown", latest().isLate)
        log.handlers.receive(family.child1, Payload.SosLocation(sosId, loc(1_005_000)), at = 10_015_000)
        assertEquals(1_005_000L, latest().loc.at)
    }

    @Test
    fun `an active alert is never pushed out of the history`() = runTest {
        val log = alerts(family.parent1)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false))
        repeat(60) {
            val id = Ids.random()
            log.handlers.receive(family.child2, Payload.SosStart(id, 10, null, true))
            log.handlers.receive(family.parent2, Payload.SosEnd(id, 11))
        }
        assertTrue(log.alerts.value.any { it.sosId == sosId })
        assertTrue(log.alerts.value.size <= 52)
    }

    @Test
    fun `the last known place does not go backwards`() = runTest {
        val log = PeerStateLog(stores)
        log.handlers.receive(family.child1, Payload.Location(loc(20)), at = 20)
        log.handlers.receive(family.child1, Payload.Location(loc(10)), at = 30)
        log.handlers.receive(family.child1, Payload.CheckIn(1), at = 40)
        val state = log.states.value.getValue(family.child1.id)
        assertEquals(20L, state.location?.at)
        assertEquals(40L, state.lastHeardAt)
        assertEquals(40L, state.checkInAt)
        assertEquals("when it was pressed", 1L, state.checkInPressedAt)
    }

    @Test
    fun `the last known place follows a clock that was put back, once it is sure`() = runTest {
        val log = PeerStateLog(stores)
        fun place() = log.states.value.getValue(family.child1.id).location?.at
        log.handlers.receive(family.child1, Payload.Location(loc(10_000_000)), at = 10_000_000)
        log.handlers.receive(family.child1, Payload.Location(loc(1_000_000)), at = 10_060_000)
        assertEquals("it may have been waiting on the phone", 10_000_000L, place())
        log.handlers.receive(family.child1, Payload.Location(loc(1_300_000)), at = 10_360_000)
        assertEquals(1_300_000L, place())
    }
}
