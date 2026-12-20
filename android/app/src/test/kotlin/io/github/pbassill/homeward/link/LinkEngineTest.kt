package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.TestPhone
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.ProcessedIds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.serializer
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** The whole link, over a real socket, against [FakeRelay]. */
class LinkEngineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val family = TestFamily()
    private val relay = FakeRelay().start()
    private val sosId = Ids.random()

    private val clock = object : Clock {
        override fun now() = System.currentTimeMillis()
        override fun elapsed() = System.nanoTime() / 1_000_000
    }

    private inner class Phone(phone: TestPhone) {
        val stores = FakeStores()
        val store: FamilyStore = runBlocking { family.store(phone, scope, stores, relay.url) }
        private val dir = folder.newFolder()
        val problems = FakeProblems()

        @Volatile
        var skew: Long? = null

        @Volatile
        var stuck: Boolean? = null
        val received = CopyOnWriteArrayList<Incoming>()
        val cursor = stores.open("cursor", StoreArea.DEVICE, Long.serializer(), 0L)
        val outbox = Outbox(File(dir, "outbox"), clock, problems)
        private val dispatcher = Dispatcher(
            store,
            ProcessedIds(File(dir, "processed"), clock),
            HeldEnvelopes(File(dir, "held"), problems),
            lazy { PayloadType.entries.associateWith { listOf(PayloadHandler { received += it }) } },
        )
        val engine = LinkEngine(
            store, dispatcher, outbox, cursor, phone.vault.signer, clock, ::RelayApi, onClockSkew = { skew = it }, onRosterStuck = { stuck = it },
        )
        val link = RelayLink(store, outbox, engine, phone.vault.signer, clock, problems)

        fun start() = apply { scope.launch { engine.run() } }

        suspend fun connected() = apply { waitUntil("connected") { engine.state.value == LinkState.Connected } }
    }

    @Before
    fun setUp() {
        relay.roster = family.signed()
    }

    @After
    fun tearDown() {
        scope.cancel()
        relay.close()
    }

    @Test
    fun `an SOS goes from a child to a parent`() = runBlocking {
        val parent = Phone(family.parent1).start().connected()
        val child = Phone(family.child1).start().connected()
        val queued = child.link.send(Payload.SosStart(sosId, 1, null, false), Address.PARENTS)
        assertTrue(queued.saved)
        assertTrue(child.link.awaitAccepted(queued.id, 20_000))
        waitUntil("the parent has it") { parent.received.isNotEmpty() }
        assertEquals(queued.id, parent.received.single().id)
        waitUntil("the cursor is saved") { parent.cursor.value.value == 1L }
        assertTrue(child.link.checkRoundTrip())
    }

    @Test
    fun `catches up from the cursor and follows it down again`() = runBlocking {
        val phone = Phone(family.parent1)
        phone.cursor.update { 5 }
        val missed = family.envelope(family.child1, Address.PARENTS, Payload.CheckIn(1))
        relay.deliver(family.envelope(family.child1, Address.PARENTS, Payload.CheckIn(0)), cursor = 4)
        relay.deliver(missed, cursor = 9)
        phone.start().connected()
        waitUntil("caught up") { phone.received.size == 1 }
        assertEquals(missed.id, phone.received.single().id)
        // After a restore the relay counts from a lower number, and live messages have none.
        relay.deliver(family.envelope(family.child1, Address.PARENTS, Payload.CheckIn(2)), cursor = 3)
        waitUntil("the lower cursor is saved") { phone.cursor.value.value == 3L }
        relay.deliver(family.envelope(family.child1, Address.PARENTS, Payload.LocationTrack(loc())))
        waitUntil("the live message arrives") { phone.received.size == 3 }
        assertEquals(3L, phone.cursor.value.value)
    }

    @Test
    fun `logs in again when the relay forgets the session`() = runBlocking {
        val child = Phone(family.child1).start().connected()
        relay.forgetSessions()
        val queued = child.link.send(Payload.CheckIn(1), Address.PARENTS)
        assertTrue(child.link.awaitAccepted(queued.id, 20_000))
    }

    @Test
    fun `tells how wrong this phone's clock is`() = runBlocking {
        relay.now = { System.currentTimeMillis() - 600_000 }
        val phone = Phone(family.parent1).start().connected()
        assertEquals(600_000.0, checkNotNull(phone.skew).toDouble(), 20_000.0)
    }

    @Test
    fun `an SOS gets through a relay that keeps failing`() = runBlocking {
        val answers = ArrayDeque(listOf(500, 507, 429, 200))
        relay.interfere = { request ->
            if (request.url.encodedPath == "/v1/envelopes") synchronized(answers) { answers.removeFirstOrNull() }?.let { MockResponse(code = it) } else null
        }
        val child = Phone(family.child1).start().connected()
        val queued = child.link.send(Payload.SosStart(sosId, 1, null, false), Address.PARENTS)
        assertTrue(child.link.awaitAccepted(queued.id, 30_000))
        assertEquals(queued.id, relay.envelopes.single().envelope.id)
    }

    @Test
    fun `reconnects at once on a new network`() = runBlocking {
        val phone = Phone(family.parent1).start().connected()
        phone.engine.reconnect()
        waitUntil("a second stream is open") { relay.requests.toList().count { it == "GET stream" } == 2 }
        phone.connected()
        phone.engine.checkAlive()
        assertEquals(LinkState.Connected, phone.engine.state.value)
    }

    @Test
    fun `learns of a new phone and accepts what it sends`() = runBlocking {
        val phone = Phone(family.parent1).start().connected()
        val child3 = TestPhone(Role.CHILD)
        val next = family.roster(2, listOf(family.parent1, family.parent2, family.child1, family.child2, child3))
        relay.roster = family.signed(next, by = family.parent2)
        // The stream's own note about the roster is lost, so the unknown sender has to be what triggers it.
        relay.deliver(family.envelope(child3, Address.PARENTS, Payload.CheckIn(1)))
        waitUntil("the message from the new phone arrives") { phone.received.size == 1 }
        assertEquals(2L, phone.store.info.value?.rosterVersion)
    }

    @Test
    fun `keeps its roster when the relay offers a forged one`() = runBlocking {
        val forged = family.roster(2, listOf(family.parent1, family.child2, TestPhone(Role.PARENT)))
        relay.roster = family.signed(forged, by = family.child1)
        val phone = Phone(family.child2).start()
        // The stream starts with a note about the roster, so by the time a message arrives it has been dealt with.
        relay.deliver(family.envelope(family.parent1, Address.ALL, Payload.Broadcast("hello")))
        waitUntil("the message arrives") { phone.received.size == 1 }
        assertTrue("GET roster" in relay.requests.toList())
        assertEquals(1L, phone.store.info.value?.rosterVersion)
    }

    @Test
    fun `a parent restores a roster that the relay has lost`() = runBlocking {
        val newer = family.roster(2, listOf(family.parent1, family.child1))
        val phone = Phone(family.parent1)
        phone.store.updateRoster(newer, family.signed(newer))
        phone.start().connected()
        waitUntil("the relay has the newer roster") { relay.roster == family.signed(newer).copy(sig = relay.roster!!.sig) }
    }

    @Test
    fun `a phone that missed a change of parents follows it step by step, and reads again what it refused`() = runBlocking {
        val newParent = TestPhone(Role.PARENT)
        val everyone = listOf(family.parent1, family.parent2, family.child1, family.child2)
        relay.roster = family.signed(family.roster(2, everyone + newParent), by = family.parent1)
        relay.roster = family.signed(family.roster(3, everyone - family.parent1 + newParent), by = newParent)
        val child3 = TestPhone(Role.CHILD)
        relay.roster = family.signed(family.roster(4, everyone - family.parent1 + newParent + child3), by = newParent)
        val phone = Phone(family.child1)
        // It got past this while it did not know the sender.
        relay.deliver(family.envelope(newParent, family.child1.id, Payload.SosEnd(sosId, 1)), cursor = 4)
        phone.cursor.update { 9 }
        relay.deliver(family.envelope(family.parent2, Address.ALL, Payload.Broadcast("later")), cursor = 12)
        phone.start()
        waitUntil("the newest roster is held") { phone.store.info.value?.rosterVersion == 4L }
        waitUntil("the end arrives after all") { phone.received.any { it.payload is Payload.SosEnd } }
        waitUntil("the cursor is back where it was") { phone.cursor.value.value == 12L }
        assertEquals("nothing is handled twice", 1, phone.received.count { it.payload is Payload.Broadcast })
        assertEquals(false, phone.stuck)
        assertEquals(
            "the family is told of each phone that came or went",
            setOf(newParent.id to true, family.parent1.id to false, child3.id to true),
            phone.store.info.value?.changes?.mapTo(HashSet()) { it.phone.id to it.added },
        )
    }

    @Test
    fun `a chain with a bad step is followed up to there, and the phone says that it is stuck`() = runBlocking {
        val newParent = TestPhone(Role.PARENT)
        val stranger = TestPhone(Role.PARENT)
        relay.roster = family.signed(family.roster(2, listOf(family.parent2, family.child1, newParent)), by = family.parent1)
        relay.roster = family.signed(family.roster(3, listOf(stranger, family.child1)), by = stranger)
        val phone = Phone(family.child1).start()
        waitUntil("it says so") { phone.stuck == true }
        assertEquals("the good step is kept: it removed a parent", 2L, phone.store.info.value?.rosterVersion)
    }

    @Test
    fun `a parent signs the family again for a restored relay that does not know who changed it last`() = runBlocking {
        val newParent = TestPhone(Role.PARENT)
        val before = family.signed()
        val second = family.roster(2, listOf(family.parent1, family.parent2, family.child1, newParent))
        val third = family.roster(3, listOf(family.parent1, family.parent2, newParent))
        val phone = Phone(family.parent1)
        phone.store.updateRoster(second, family.signed(second))
        phone.store.updateRoster(third, family.signed(third, by = newParent))
        relay.restoreRoster(before)
        phone.start()
        waitUntil("the relay has a roster that it can check") { relay.roster?.by == family.parent1.id && relay.roster != before }
        waitUntil("and this phone holds the same one") { phone.store.identity.value?.signedRoster == relay.roster }
        assertEquals(third.devices.map { it.id }, phone.store.identity.value?.roster?.devices?.map { it.id })
        // Both follow a moment after it is saved.
        waitUntil("the app sees it") { phone.store.info.value?.rosterVersion == 4L }
        waitUntil("and nothing is stuck") { phone.stuck == false }
    }

    @Test
    fun `an SOS logs in by itself, while everything else waits for a relay that does not answer`() = runBlocking {
        val child = Phone(family.child1)
        val first = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.atomic.AtomicInteger()
        relay.interfere = { request ->
            // The first to log in is left hanging.
            if (request.url.encodedPath == "/v1/auth/challenge" && asked.getAndIncrement() == 0) first.await()
            null
        }
        child.link.send(Payload.CheckIn(1), Address.PARENTS)
        child.start()
        waitUntil("something is stuck") { asked.get() > 0 }
        val queued = child.link.send(Payload.SosStart(sosId, 1, null, false), Address.PARENTS)
        val inTime = child.link.awaitAccepted(queued.id, 6_000)
        first.countDown()
        assertTrue(inTime)
    }

    @Test
    fun `the moment of joining is kept by the relay's clock`() = runBlocking {
        relay.now = { System.currentTimeMillis() - 600_000 }
        val phone = Phone(family.parent1)
        val began = System.currentTimeMillis()
        phone.store.save(checkNotNull(phone.store.identity.value).copy(pairedAt = began), family.secrets(family.parent1))
        phone.start().connected()
        assertEquals(began - 600_000.0, checkNotNull(phone.store.info.value?.joinedAt).toDouble(), 20_000.0)
    }

    @Test
    fun `stops when the phone leaves the family`() = runBlocking {
        val phone = Phone(family.parent1).start().connected()
        phone.store.forget()
        waitUntil("not paired") { phone.engine.state.value == LinkState.NotPaired }
        assertFalse(phone.link.checkRoundTrip())
    }

    @Test
    fun `says when the relay does not accept this phone`() = runBlocking {
        relay.roster = family.signed(family.roster(2, listOf(family.parent1, family.parent2, family.child1)))
        val phone = Phone(family.child2).start()
        waitUntil("refused") { phone.engine.state.value == LinkState.Waiting(LinkState.Reason.NOT_ACCEPTED) }
    }

    private fun loc() = Loc(51.5, -0.1, 5.0, at = 1, src = "gps", battery = 50)
}
