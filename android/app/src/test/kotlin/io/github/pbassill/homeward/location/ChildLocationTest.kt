package io.github.pbassill.homeward.location

import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.sos.VirtualClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChildLocationTest {
    private class FakeFixes : FixSource {
        override val changes = MutableStateFlow(0)
        val asked = mutableListOf<LocationMode>()
        var problem: StatusProblem? = null
        var failure: RuntimeException? = null
        var known: Loc? = null
        var onFix: ((Loc) -> Unit)? = null

        override fun lastKnown() = known

        override fun request(mode: LocationMode, onFix: (Loc) -> Unit): StatusProblem? {
            asked += mode
            failure?.let { throw it }
            this.onFix = onFix
            return problem
        }

        override fun stop() {
            onFix = null
        }
    }

    private inner class World(val test: TestScope, role: Role = Role.CHILD) {
        val fixes = FakeFixes()
        val link = FakeLink()
        val problems = FakeProblems()
        val clock = VirtualClock(test.testScheduler)
        val family = FakeFamily.of(role)
        val released = MutableStateFlow(false)
        val location = ChildLocation(fixes, family, link, clock, problems, test.backgroundScope, FakeStores(), released)

        fun pass(millis: Long) {
            test.advanceTimeBy(millis)
            test.runCurrent()
        }

        fun fix(lat: Double = 51.5, acc: Double = 10.0) {
            fixes.onFix?.invoke(Loc(lat, -0.12, acc, at = clock.now(), src = "fused", battery = 50))
            test.runCurrent()
        }

        fun saved() = link.payloads.count { it is Payload.Location }
        fun live() = link.payloads.count { it is Payload.LocationTrack }
    }

    private fun world(role: Role = Role.CHILD, check: World.() -> Unit) = runTest {
        World(this, role).apply {
            location.start()
            runCurrent()
            check()
        }
    }

    @Test
    fun `a parent's phone never asks where it is`() = world(Role.PARENT) {
        location.watchUntil(clock.now() + 60_000)
        pass(60_000)
        assertEquals(emptyList<LocationMode>(), fixes.asked)
    }

    @Test
    fun `a phone that its parents have released is no longer followed, except during an SOS`() = world {
        fix()
        assertEquals(1, saved())
        released.value = true
        pass(20 * 60_000)
        assertNull("nobody asks where it is", fixes.onFix)
        watch("p", clock.now())
        assertNull(fixes.onFix)
        assertEquals(1, saved())
        location.setSos(true)
        pass(1)
        assertEquals(LocationMode.SOS, fixes.asked.last())
        fix(lat = 52.0)
        assertEquals(52.0, location.last.value?.lat)
        location.setSos(false)
        pass(1)
        assertNull(fixes.onFix)
    }

    @Test
    fun `knows the last place before the first fix`() = runTest {
        val world = World(this)
        world.fixes.known = Loc(51.5, -0.12, 30.0, at = 5, src = "gps", battery = 50)
        world.location.start()
        runCurrent()
        assertEquals(world.fixes.known, world.location.last.value)
    }

    @Test
    fun `idle places are sent every ten minutes, or sooner when the child has moved`() = world {
        fix()
        assertEquals(1, saved())
        pass(5 * 60_000)
        fix(lat = 51.5001)
        assertEquals("11 metres is not a move", 1, saved())
        fix(lat = 51.52)
        assertEquals(2, saved())
        pass(10 * 60_000)
        fix(lat = 51.52)
        assertEquals(3, saved())
        assertEquals("nobody is watching", 0, live())
    }

    @Test
    fun `a watching parent gets live places until the lease runs out`() = world {
        location.watchUntil(clock.now() + 120_000)
        pass(0)
        assertEquals(LocationMode.WATCHED, location.mode.value)
        repeat(60) {
            fix(lat = 51.5 + it * 1e-6)
            pass(1_000)
        }
        assertEquals(12, live())
        location.watchUntil(clock.now() + 120_000)
        pass(119_000)
        assertEquals("renewed", LocationMode.WATCHED, location.mode.value)
        pass(2_000)
        assertEquals(LocationMode.IDLE, location.mode.value)
        assertEquals(LocationMode.IDLE, fixes.asked.last())
        val before = live()
        fix(lat = 52.0)
        assertEquals(before, live())
    }

    @Test
    fun `a lease never lasts longer than ten minutes, and a past one does nothing`() = world {
        location.watchUntil(clock.now() - 5_000)
        assertEquals(LocationMode.IDLE, location.mode.value)
        location.watchUntil(Long.MAX_VALUE)
        pass(10 * 60_000 + 1)
        assertEquals(LocationMode.IDLE, location.mode.value)
    }

    private fun World.watch(from: String, sentAt: Long): LocationMode {
        val watch = Incoming("i", Peer(from, Role.PARENT, null), "me", sentAt, clock.now(), Payload.Watch(sentAt + 120_000))
        test.backgroundScope.launch { location.onWatch(watch) }
        pass(0)
        return location.mode.value
    }

    @Test
    fun `a parent whose clock is somewhat wrong can still watch`() = world {
        for (wrong in listOf(-9 * 60_000L, 9 * 60_000L)) {
            assertEquals(LocationMode.WATCHED, watch("p$wrong", clock.now() + wrong))
            pass(121_000)
            assertEquals(LocationMode.IDLE, location.mode.value)
        }
    }

    /** A relay could send old requests again and again, to run the battery down. */
    @Test
    fun `an old request to watch does nothing, and nor does one that comes again`() = world {
        assertEquals(LocationMode.IDLE, watch("p", clock.now() - 11 * 60_000))
        assertEquals(LocationMode.IDLE, watch("p", clock.now() + 11 * 60_000))
        val sentAt = clock.now()
        assertEquals(LocationMode.WATCHED, watch("p", sentAt))
        pass(121_000)
        assertEquals("the same one", LocationMode.IDLE, watch("p", sentAt))
        assertEquals("an earlier one", LocationMode.IDLE, watch("p", sentAt - 1))
        assertEquals("the other parent", LocationMode.WATCHED, watch("q", sentAt))
        pass(121_000)
        assertEquals("a new one", LocationMode.WATCHED, watch("p", clock.now()))
    }

    @Test
    fun `an SOS beats a lease, and the lease comes back if it still runs`() = world {
        location.watchUntil(clock.now() + 600_000)
        location.setSos(true)
        pass(1_000)
        assertEquals(LocationMode.SOS, location.mode.value)
        assertEquals(LocationMode.SOS, fixes.asked.last())
        location.setSos(false)
        assertEquals(LocationMode.WATCHED, location.mode.value)
    }

    @Test
    fun `says when it finds nothing, asks again, and takes it back`() = world {
        location.setSos(true)
        pass(61_000)
        assertTrue(StatusProblem.LOCATION_NO_FIX in problems.current.value)
        assertTrue(fixes.asked.count { it == LocationMode.SOS } >= 2)
        fix()
        assertFalse(StatusProblem.LOCATION_NO_FIX in problems.current.value)
        val before = fixes.asked.size
        repeat(120) {
            fix(lat = 51.0 + it * 1e-3)
            pass(1_000)
        }
        assertEquals("left alone while it works", before, fixes.asked.size)
        pass(120_000)
        assertTrue("and asked again when it stops", fixes.asked.size > before)
    }

    @Test
    fun `location switched off or refused is reported, and noticed when it returns`() = world {
        fixes.problem = StatusProblem.LOCATION_OFF
        fixes.changes.value++
        pass(1)
        assertTrue(StatusProblem.LOCATION_OFF in problems.current.value)
        fixes.problem = null
        fixes.failure = SecurityException("no")
        pass(31_000)
        assertTrue(StatusProblem.LOCATION_OFF in problems.current.value)
        fixes.failure = null
        fixes.changes.value++
        pass(1)
        assertEquals(emptySet<StatusProblem>(), problems.current.value)
    }

    @Test
    fun `a place that could not be sent is tried again with the next one`() = world {
        link.failure = IllegalStateException("not now")
        fix()
        assertEquals(0, saved())
        link.failure = null
        fix(lat = 51.50001)
        assertEquals(1, saved())
    }

    @Test
    fun `a rough fix does not hide a good one, unless the good one is old`() {
        val good = Loc(51.5, -0.12, 5.0, at = 100_000, src = "gps", battery = 50)
        val rough = good.copy(acc = 800.0, src = "fused")
        assertTrue(LocationRules.isBetter(null, rough))
        assertFalse(LocationRules.isBetter(good, rough.copy(at = 101_000)))
        assertTrue(LocationRules.isBetter(good, rough.copy(at = 115_000)))
        assertTrue(LocationRules.isBetter(good, good.copy(acc = 14.0, at = 101_000)))
        assertTrue("the clock was put back", LocationRules.isBetter(good, rough.copy(at = 10)))
    }

    @Test
    fun `distances are right`() {
        val a = Loc(51.5, 0.0, 1.0, at = 0, src = "", battery = 0)
        assertEquals(0.0, metresBetween(a, a), 0.0)
        assertEquals(111_195.0, metresBetween(a, a.copy(lat = 52.5)), 100.0)
        assertEquals(69_220.0, metresBetween(a, a.copy(lon = 1.0)), 100.0)
    }
}
