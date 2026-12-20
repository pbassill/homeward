package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.TestPhone
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.Receipt
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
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
        assertEquals(listOf(family.child1.id, Address.PARENTS), link.sent.map { it.to })
    }

    @Test
    fun `one child cannot touch another's alert`() = runTest {
        val log = alerts(family.parent1)
        log.handlers.receive(family.child1, Payload.SosStart(sosId, 10, null, false))
        log.handlers.receive(family.child2, Payload.SosSafe(sosId))
        assertNull(log.alerts.value.single { it.child == family.child1.id }.safeAt)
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
    }
}
