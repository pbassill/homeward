package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.StatusProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OutboxTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val clock = FakeClock()
    private val problems = FakeProblems()
    private val family = TestFamily()
    private val dir by lazy { File(folder.root, "outbox") }
    private val loc = Loc(lat = 51.5, lon = -0.1, acc = 5.0, at = clock.now(), src = "gps", battery = 80)
    private val sosId = Ids.random()

    private fun outbox() = Outbox(dir, clock, problems)

    private fun Outbox.add(payload: Payload): Envelope =
        family.envelope(family.child1, Address.PARENTS, payload).also { add(it, payload.type) }

    private fun Outbox.drain(lane: Lane): List<String> =
        generateSequence { next(lane)?.id?.also(::accepted) }.toList()

    @Test
    fun `survives a restart and keeps its order`() {
        val first = outbox()
        val ids = List(12) { first.add(Payload.CheckIn(it.toLong())).id }
        assertEquals(ids, outbox().drain(Lane.ORDINARY))
        assertTrue(outbox().pending.value.isEmpty())
    }

    @Test
    fun `an SOS has its own lane, with the alert first and then the newest place`() {
        val outbox = outbox()
        val checkIn = outbox.add(Payload.CheckIn(1))
        val older = outbox.add(Payload.SosLocation(sosId, loc))
        val newer = outbox.add(Payload.SosLocation(sosId, loc.copy(lat = 51.6)))
        val start = outbox.add(Payload.SosStart(sosId, 1, null, false))
        assertEquals(listOf(start.id, newer.id, older.id), outbox.drain(Lane.SOS))
        assertEquals(listOf(checkIn.id), outbox.drain(Lane.ORDINARY))
    }

    @Test
    fun `only the newest of each latest slot is kept`() {
        val outbox = outbox()
        outbox.add(Payload.Location(loc))
        val newest = outbox.add(Payload.Location(loc.copy(lat = 51.6)))
        assertEquals(listOf(newest.id), outbox().drain(Lane.ORDINARY))
        assertEquals(setOf(newest.id), outbox.pending.value)
    }

    @Test
    fun `live messages go stale and are never written down`() {
        val outbox = outbox()
        val live = outbox.add(Payload.LocationTrack(loc))
        assertEquals(live.id, outbox.next(Lane.ORDINARY)?.id)
        assertNull(outbox().next(Lane.ORDINARY))
        clock.advance(31_000)
        assertNull(outbox.next(Lane.ORDINARY))
        assertTrue(outbox.wasRefused(live.id))
    }

    @Test
    fun `ordinary messages expire after thirty days but an SOS never does`() {
        val outbox = outbox()
        outbox.add(Payload.CheckIn(1))
        val start = outbox.add(Payload.SosStart(sosId, 1, loc, false))
        clock.advance(400L * 24 * 60 * 60 * 1000)
        assertNull(outbox.next(Lane.ORDINARY))
        assertEquals(start.id, outbox.next(Lane.SOS)?.id)
    }

    @Test
    fun `still sends what it could not save, and says so`() {
        // A file where the folder should be makes every write fail, as a full disk does.
        dir.writeText("")
        val outbox = outbox()
        val payload = Payload.SosStart(sosId, 1, loc, false)
        val envelope = family.envelope(family.child1, Address.PARENTS, payload)
        assertFalse(outbox.add(envelope, payload.type))
        assertEquals(envelope, outbox.next(Lane.SOS))
        assertTrue(StatusProblem.STORAGE_LOW in problems.current.value)
    }

    @Test
    fun `one damaged item does not take the others with it`() {
        val first = outbox()
        first.add(Payload.CheckIn(1))
        val second = first.add(Payload.CheckIn(2))
        dir.listFiles().orEmpty().minBy { it.name }.writeText("rubbish")
        assertEquals(listOf(second.id), outbox().drain(Lane.ORDINARY))
        assertTrue(StatusProblem.STORAGE_DAMAGED in problems.current.value)
    }

    @Test
    fun `something put off lets others go first`() {
        val outbox = outbox()
        val start = outbox.add(Payload.SosStart(sosId, 1, loc, false))
        val safe = outbox.add(Payload.SosSafe(sosId))
        outbox.putOff(start.id, 5_000)
        assertEquals(safe.id, outbox.next(Lane.SOS)?.id)
        outbox.accepted(safe.id)
        assertNull(outbox.next(Lane.SOS))
        assertEquals(5_000L, outbox.millisUntilDue(Lane.SOS))
        clock.advance(5_000)
        assertEquals(start.id, outbox.next(Lane.SOS)?.id)
    }
}
