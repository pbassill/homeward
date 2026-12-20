package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.TestPhone
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Retain
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.store.ProcessedIds
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DispatcherTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val family = TestFamily()
    private val clock = FakeClock()
    private val stores = FakeStores()
    private val handled = mutableListOf<Incoming>()
    private var handler = PayloadHandler { handled += it }
    private val sosId = Ids.random()
    private val start = Payload.SosStart(sosId, 1, null, false)

    private val held by lazy { HeldEnvelopes(File(folder.root, "held"), FakeProblems()) }
    private fun processed() = ProcessedIds(File(folder.root, "processed"), clock)

    private suspend fun TestScope.dispatcher(phone: TestPhone, processed: ProcessedIds = processed()) = Dispatcher(
        family.store(phone, backgroundScope, stores),
        processed,
        held,
        lazy { PayloadType.entries.associateWith { listOf(PayloadHandler { handler.handle(it) }) } },
    )

    @Test
    fun `hands a genuine SOS to its handler once`() = runTest {
        val dispatcher = dispatcher(family.parent1)
        val envelope = family.envelope(family.child1, Address.PARENTS, start)
        assertEquals(Verdict.HANDLED, dispatcher.receive(envelope, 5))
        assertEquals(Verdict.DUPLICATE, dispatcher.receive(envelope, 5))
        val incoming = handled.single()
        assertEquals(start, incoming.payload)
        assertEquals(family.child1.id, incoming.from.id)
        assertEquals("Phone", incoming.from.name)
        assertEquals(5L, incoming.receivedAt)
    }

    @Test
    fun `remembers across a restart`() = runTest {
        val envelope = family.envelope(family.child1, Address.PARENTS, start)
        dispatcher(family.parent1).receive(envelope, 5)
        assertEquals(Verdict.DUPLICATE, dispatcher(family.parent1, processed()).receive(envelope, 5))
    }

    @Test
    fun `refuses what was altered, misaddressed, forged or not allowed`() = runTest {
        val parent = dispatcher(family.parent1)
        val good = family.envelope(family.child1, Address.PARENTS, start)
        val stranger = TestPhone(Role.CHILD)
        val impostor = TestPhone(Role.CHILD, id = family.child1.id)
        assertEquals(Verdict.REJECTED, parent.receive(good.copy(ts = good.ts + 1), 5))
        assertEquals(Verdict.REJECTED, parent.receive(good.copy(retain = Retain.LIVE), 5))
        assertEquals(Verdict.REJECTED, parent.receive(good.copy(v = 2), 5))
        assertEquals(Verdict.REJECTED, parent.receive(family.envelope(impostor, Address.PARENTS, start), 5))
        assertEquals(Verdict.UNKNOWN_SENDER, parent.receive(family.envelope(stranger, Address.PARENTS, start), 5))
        assertEquals(Verdict.REJECTED, parent.receive(family.envelope(family.child1, Address.PARENTS, start, family = Ids.random()), 5))
        // A child may not address the other child, and this is not for us anyway.
        assertEquals(Verdict.REJECTED, parent.receive(family.envelope(family.child1, family.child2.id, Payload.CheckIn(1)), 5))
        assertEquals(Verdict.REJECTED, parent.receive(family.envelope(family.parent2, family.child1.id, Payload.Watch(1)), 5))
        // Our own message, sent back to us.
        assertEquals(Verdict.REJECTED, parent.receive(family.envelope(family.parent1, Address.ALL, Payload.Broadcast("hi")), 5))
        assertTrue(handled.isEmpty())
    }

    @Test
    fun `a child cannot give orders`() = runTest {
        val parent = dispatcher(family.parent1)
        val end = Payload.SosEnd(sosId, 2)
        assertEquals(Verdict.REJECTED, parent.receive(family.envelope(family.child2, Address.PARENTS, end), 5))
        val child = dispatcher(family.child1)
        assertEquals(Verdict.REJECTED, child.receive(family.envelope(family.child2, family.child1.id, end), 5))
        assertTrue(handled.isEmpty())
    }

    @Test
    fun `an SOS is not lost because a clock is wrong`() = runTest {
        val old = FakeClock(wall = 1_000)
        assertEquals(Verdict.HANDLED, dispatcher(family.parent1).receive(family.envelope(family.child1, Address.PARENTS, start, old), clock.now()))
        assertTrue(handled.single().clocksDisagree)
    }

    @Test
    fun `skips a type from a newer version without trouble`() = runTest {
        val dispatcher = dispatcher(family.parent1)
        val envelope = family.envelope(family.child1, Address.PARENTS, """{"t":"hologram","x":1}""".toByteArray(), Retain.QUEUE)
        assertEquals(Verdict.IGNORED, dispatcher.receive(envelope, 5))
        assertEquals(Verdict.DUPLICATE, dispatcher.receive(envelope, 5))
        val nonsense = family.envelope(family.child1, Address.PARENTS, "nonsense".toByteArray(), Retain.QUEUE)
        assertEquals(Verdict.REJECTED, dispatcher.receive(nonsense, 5))
    }

    @Test
    fun `keeps an SOS that arrives before the first unlock and deals with it afterwards`() = runTest {
        val dispatcher = dispatcher(family.parent1)
        stores.unlocked = false
        val envelope = family.envelope(family.child1, Address.PARENTS, start)
        assertEquals(Verdict.HELD, dispatcher.receive(envelope, 5))
        dispatcher.retryHeld()
        assertEquals(1, held.count.value)
        // It is on disk, so a restart does not lose it.
        assertEquals(envelope, HeldEnvelopes(File(folder.root, "held"), FakeProblems()).all().single().envelope)

        stores.unlocked = true
        testScheduler.runCurrent()
        dispatcher.retryHeld()
        assertEquals(start, handled.single().payload)
        assertEquals(5L, handled.single().receivedAt)
        assertEquals(0, held.count.value)
    }

    @Test
    fun `a handler that fails or hangs gets the message again`() = runTest {
        val dispatcher = dispatcher(family.parent1)
        val working = handler
        val envelope = family.envelope(family.child1, Address.PARENTS, start)
        handler = PayloadHandler { throw IOException("full") }
        assertEquals(Verdict.HELD, dispatcher.receive(envelope, 5))
        handler = PayloadHandler { awaitCancellation() }
        repeat(30) { dispatcher.retryHeld() }
        assertEquals(1, held.count.value)
        handler = working
        dispatcher.retryHeld()
        assertEquals(start, handled.single().payload)
        assertEquals(0, held.count.value)
    }

    @Test
    fun `an ordinary message that always fails is given up in the end`() = runTest {
        val dispatcher = dispatcher(family.parent1)
        handler = PayloadHandler { error("broken") }
        assertEquals(Verdict.HELD, dispatcher.receive(family.envelope(family.child1, Address.PARENTS, Payload.CheckIn(1)), 5))
        repeat(30) { dispatcher.retryHeld() }
        assertEquals(0, held.count.value)
    }

    @Test
    fun `says so when it cannot even save a message for later`() = runTest {
        File(folder.root, "held").writeText("")
        val dispatcher = dispatcher(family.parent1)
        handler = PayloadHandler { throw IOException("full") }
        val envelope = family.envelope(family.child1, Address.PARENTS, start)
        val failure = runCatching { dispatcher.receive(envelope, 5) }.exceptionOrNull()
        assertThrows(IOException::class.java) { failure?.let { throw it } }
    }

    @Test
    fun `processed ids are forgotten after five weeks`() {
        val id = Ids.random()
        processed().add(id, persist = true)
        val live = Ids.random()
        processed().add(live, persist = false)
        assertTrue(id in processed())
        assertTrue(live !in processed())
        clock.advance(36L * 24 * 60 * 60 * 1000)
        assertTrue(id !in processed())
    }
}
