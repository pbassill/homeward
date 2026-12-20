package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class OutboxSenderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val family = TestFamily()
    private val nudges = Nudges()
    private val sosId = Ids.random()
    private val gone = Ids.random()
    private val attempts = mutableListOf<Pair<Long, String>>()

    /** Both lanes against [relay], in virtual time. */
    private fun TestScope.start(relay: suspend (Envelope) -> Unit): Outbox {
        val clock = object : Clock {
            override fun now() = 1_760_000_000_000 + currentTime
            override fun elapsed() = currentTime
        }
        val outbox = Outbox(folder.newFolder(), clock, FakeProblems())
        for (lane in Lane.entries) {
            val sender = OutboxSender(outbox, lane, nudges, Backoff(), { false }, { it == gone }) {
                attempts += currentTime to it.id
                relay(it)
            }
            backgroundScope.launch { sender.run() }
        }
        return outbox
    }

    private fun Outbox.add(payload: Payload): String =
        family.envelope(family.child1, Address.PARENTS, payload).also { add(it, payload.type) }.id

    @Test
    fun `an SOS is retried for ever, never more than five seconds apart`() = runTest {
        val outbox = start { throw IOException("no network") }
        outbox.add(Payload.SosStart(sosId, 1, null, false))
        advanceTimeBy(60 * 60_000)
        val gaps = attempts.zipWithNext { a, b -> b.first - a.first }
        assertTrue(gaps.size > 700)
        assertTrue(gaps.all { it <= 5_000 })
        assertEquals(1, outbox.pending.value.size)
    }

    @Test
    fun `ordinary messages wait longer each time, up to two minutes`() = runTest {
        val outbox = start { throw RelayException(503, "unavailable") }
        outbox.add(Payload.CheckIn(1))
        advanceTimeBy(60 * 60_000)
        val gaps = attempts.zipWithNext { a, b -> b.first - a.first }
        assertTrue(gaps.first() <= 5_000)
        assertTrue(gaps.last() in 90_000..120_000)
    }

    @Test
    fun `a slow ordinary message does not hold up an SOS`() = runTest {
        var accepted = 0L
        val outbox = start { if (family.openAsParent(it).decodeToString().contains("checkin")) delay(1_000_000) else accepted = currentTime }
        outbox.add(Payload.CheckIn(1))
        runCurrent()
        advanceTimeBy(1_000)
        outbox.add(Payload.SosStart(sosId, 1, null, false))
        runCurrent()
        assertEquals(1_000L, accepted)
    }

    @Test
    fun `a refused SOS is kept and does not hold up the next`() = runTest {
        var bad = ""
        val outbox = start { if (it.id == bad) throw RelayException(400, "bad_envelope") }
        bad = family.envelope(family.child1, Address.PARENTS, Payload.SosStart(sosId, 1, null, false))
            .also { outbox.add(it, PayloadType.SOS_START) }.id
        val good = outbox.add(Payload.SosSafe(sosId))
        runCurrent()
        assertEquals(setOf(bad), outbox.pending.value)
        assertEquals(listOf(bad, good), attempts.map { it.second })
        advanceTimeBy(60_000)
        assertTrue(attempts.count { it.second == bad } > 10)
    }

    @Test
    fun `the end of an SOS is dropped only when both the relay and our roster say the phone has left`() = runTest {
        val outbox = start { throw RelayException(400, "unknown_recipient") }
        fun end(to: String) = family.envelope(family.parent1, to, Payload.SosEnd(sosId, 1))
            .also { outbox.add(it, PayloadType.SOS_END) }.id
        val left = end(gone)
        val known = end(family.child1.id)
        advanceTimeBy(60_000)
        assertEquals("a relay with an old roster may be wrong about this one", setOf(known), outbox.pending.value)
        assertEquals(1, attempts.count { it.second == left })
        assertTrue(attempts.count { it.second == known } > 10)
    }

    @Test
    fun `a refused ordinary message is dropped`() = runTest {
        val outbox = start { throw RelayException(413, "too_large") }
        val id = outbox.add(Payload.CheckIn(1))
        runCurrent()
        assertTrue(outbox.pending.value.isEmpty())
        assertTrue(outbox.wasRefused(id))
    }

    @Test
    fun `nothing counts as accepted except a receipt`() = runTest {
        for (status in listOf(200, 204, 302, 401, 408, 429, 500, 507)) assertTrue("$status", isWorthRetrying(status))
        for (status in listOf(400, 403, 404, 409, 413)) assertTrue("$status", !isWorthRetrying(status))
    }

    @Test
    fun `a nudge ends the wait`() = runTest {
        var online = false
        val outbox = start { if (!online) throw IOException("no network") }
        outbox.add(Payload.CheckIn(1))
        advanceTimeBy(30 * 60_000)
        online = true
        nudges.nudge()
        runCurrent()
        assertTrue(outbox.pending.value.isEmpty())
    }
}
