@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeSosState
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.store.SosStateFile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SosEngineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun world(state: SosState = FakeSosState(), check: TestScope.(SosWorld) -> Unit) = runTest { check(SosWorld(this, state)) }

    private fun TestScope.askToEnd(world: SosWorld, sosId: String, byParent: Boolean) {
        val asked = launch { world.engine.askToEnd(sosId, byParent) }
        world.pass(10_000)
        assertTrue(asked.isCompleted)
    }

    private fun SosWorld.assertAlertAndPlacesGo() {
        val before = link.sent<Payload.SosLocation>().size
        place(lat = 51.0 + clock.now() % 1000 / 1000.0)
        pass(3_000)
        place(lat = 52.0)
        pass(1)
        assertEquals(1, link.sent<Payload.SosStart>().size)
        assertTrue("places still go out", link.sent<Payload.SosLocation>().size > before)
        assertEquals(LocationMode.SOS, location.mode.value)
    }

    @Test
    fun `the alert goes out first with the last known place, and then the display goes dark`() = world { world ->
        val loc = world.place()
        world.hold()
        val start = world.link.sent<Payload.SosStart>().single()
        assertEquals(Payload.SosStart(world.sosId, START, loc, drill = false), start)
        assertEquals(listOf("sos.start", "display off"), world.log.take(2))
        assertTrue(world.log.containsAll(listOf("audio", "video", "service", "sos.location")))
        assertTrue(world.phone.awake)
        assertEquals(world.link.fake.sent.first().id, world.state.active.value?.startEnvelope)
        assertEquals(emptySet<StatusProblem>(), world.problems.current.value)
    }

    @Test
    fun `an alert without any place does not wait for one`() = world { world ->
        world.hold()
        assertNull(world.link.sent<Payload.SosStart>().single().loc)
    }

    @Test
    fun `every part may fail at its start, by exception or by error, without stopping the others`() {
        val failures = listOf(SecurityException("no"), IllegalStateException("no"), OutOfMemoryError("no"), NoClassDefFoundError("no"))
        for (failure in failures) for (name in listOf("service", "audio", "video")) world { world ->
            val parts = mapOf("service" to world.service, "audio" to world.audio, "video" to world.video)
            val broken = parts.getValue(name)
            broken.atStart = failure
            world.hold()
            world.pass(60_000)
            world.assertAlertAndPlacesGo()
            assertTrue("$name is tried again", broken.starts > 3)
            for ((other, part) in parts - name) {
                assertTrue("$other keeps running", part.running)
                assertEquals("$other is not disturbed", 1, part.starts)
            }
            assertEquals(name == "audio", StatusProblem.SOS_AUDIO_FAILED in world.problems.current.value)
            assertEquals(name == "video", StatusProblem.SOS_VIDEO_FAILED in world.problems.current.value)
        }
    }

    @Test
    fun `every part may fail midway and comes back without disturbing the others`() {
        for (name in listOf("service", "audio", "video")) world { world ->
            val parts = mapOf("service" to world.service, "audio" to world.audio, "video" to world.video)
            parts.getValue(name).midwayAfter = 30_000
            world.hold()
            world.pass(30_500)
            assertFalse(parts.getValue(name).running)
            world.pass(1_000)
            assertEquals(2, parts.getValue(name).starts)
            assertTrue(parts.values.all { it.running })
            assertEquals(1, (parts - name).values.maxOf { it.starts })
            assertEquals("the problem is cleared", emptySet<StatusProblem>(), world.problems.current.value)
            world.assertAlertAndPlacesGo()
        }
    }

    @Test
    fun `when the alert cannot be queued everything else starts, and it is tried until it works`() = world { world ->
        world.link.fake.failure = IllegalStateException("the keys are not available")
        world.hold()
        world.pass(2_000)
        assertEquals(1, world.phone.locks)
        assertTrue(world.audio.running && world.video.running)
        world.pass(20_000)
        assertEquals("the texts do not depend on it", 2, world.texts.size)
        world.link.fake.failure = null
        world.pass(5_000)
        assertEquals(1, world.link.sent<Payload.SosStart>().size)
    }

    @Test
    fun `a place that cannot be sent does not stop the places after it`() = world { world ->
        world.hold()
        world.link.fake.failure = IllegalStateException("briefly unavailable")
        world.place()
        world.pass(3_000)
        world.link.fake.failure = null
        world.pass(5_000)
        world.assertAlertAndPlacesGo()
    }

    @Test
    fun `a display that will not go dark changes nothing else`() = world { world ->
        world.phone.refusesToLock = true
        world.hold()
        world.pass(100)
        assertTrue(world.audio.running && world.video.running && world.service.running)
        world.assertAlertAndPlacesGo()
    }

    @Test
    fun `an SOS that cannot be saved still goes out`() = world(FakeSosState().apply { saving = false }) { world ->
        world.link.fake.saving = false
        world.hold()
        world.pass(100)
        world.assertAlertAndPlacesGo()
        assertNull("after a restart the alert must be sent again", world.state.active.value?.startEnvelope)
    }

    @Test
    fun `every later press is a new alert, with the place and the recording of now`() = world { world ->
        world.hold()
        val first = world.sosId
        world.pass(30_000)
        world.place(lat = 51.7)
        world.hold()
        val second = world.sosId
        assertNotEquals(first, second)
        assertEquals(listOf(first, second), world.link.sent<Payload.SosStart>().map { it.sosId })
        assertEquals(51.7, world.link.sent<Payload.SosStart>().last().loc?.lat)
        assertEquals("it looks the same", 2, world.phone.locks)
        assertTrue(world.audio.running && world.video.running && world.service.running && world.phone.awake)
        askToEnd(world, first, byParent = true)
        assertEquals("a late end for the earlier one changes nothing", second, world.sosId)
        assertTrue(world.audio.running && world.video.running)
    }

    @Test
    fun `pressing every few seconds still sends a new alert each half minute`() = world { world ->
        repeat(13) {
            world.hold()
            world.pass(5_000)
        }
        assertEquals(3, world.link.sent<Payload.SosStart>().size)
    }

    @Test
    fun `a press within half a minute is the same alert, but the display goes dark again`() = world { world ->
        world.hold()
        val sosId = world.sosId
        world.pass(5_000)
        repeat(3) { world.hold() }
        world.hold(drill = true)
        world.pass(5_000)
        assertEquals(sosId, world.sosId)
        assertFalse(checkNotNull(world.state.active.value).drill)
        assertEquals(1, world.link.sent<Payload.SosStart>().size)
        assertEquals(5, world.phone.locks)
        assertEquals(1, world.audio.starts)
    }

    @Test
    fun `two holds at the same moment make one SOS`() = world { world ->
        world.engine.begin(drill = false)
        world.engine.begin(drill = false)
        world.pass(1_000)
        assertEquals(1, world.link.sent<Payload.SosStart>().size)
    }

    @Test
    fun `practice does everything the same, and is marked`() = world { world ->
        world.hold(drill = true)
        assertTrue(world.link.sent<Payload.SosStart>().single().drill)
        assertEquals(1, world.phone.locks)
        assertTrue(world.audio.running && world.video.running)
    }

    @Test
    fun `practice ends by itself after five minutes, with no word from anybody`() = world { world ->
        world.link.reachable.value = false
        world.hold(drill = true)
        world.pass(SosMachine.PRACTICE_MILLIS - 1_000)
        assertTrue(world.audio.running && world.video.running)
        world.pass(2_000)
        assertNull(world.state.active.value)
        assertFalse(world.audio.running || world.video.running || world.service.running || world.phone.awake)
    }

    @Test
    fun `whoever holds the phone can stop practice, and never a real one`() = world { world ->
        world.hold(drill = true)
        world.engine.stopPractice()
        world.pass(1_000)
        assertNull(world.state.active.value)
        assertFalse(world.audio.running || world.phone.awake)
        world.hold()
        world.engine.stopPractice()
        world.pass(SosMachine.PRACTICE_MILLIS * 2)
        assertNotNull(world.state.active.value)
        assertTrue(world.audio.running && world.video.running)
    }

    @Test
    fun `the limit of a practice that became real does not end the real one`() = world { world ->
        world.hold(drill = true)
        world.pass(60_000)
        world.hold()
        world.pass(SosMachine.PRACTICE_MILLIS * 2)
        assertNotNull(world.state.active.value)
        assertTrue(world.audio.running && world.video.running)
    }

    @Test
    fun `practice does not come back after a restart`() = world { world ->
        world.hold(drill = true)
        world.restart()
        world.pass(5_000)
        assertNull(world.state.active.value)
        assertFalse(world.audio.running || world.video.running || world.phone.awake)
    }

    @Test
    fun `a real hold during practice sends a real alert`() = world { world ->
        world.hold(drill = true)
        val practice = world.sosId
        world.pass(5_000)
        world.hold()
        world.pass(5_000)
        assertNotEquals(practice, world.sosId)
        assertEquals(listOf(true, false), world.link.sent<Payload.SosStart>().map { it.drill })
        assertTrue(world.audio.running && world.video.running)
        askToEnd(world, practice, byParent = true)
        assertNotNull("ending the practice does not end the real one", world.state.active.value)
        assertTrue(world.audio.running)
    }

    private val SosWorld.places get() = link.sent<Payload.SosLocation>().map { it.loc.lat }

    @Test
    fun `the first fresh place goes out at once, and not behind the old one`() = world { world ->
        world.place(lat = 51.1)
        world.hold()
        world.pass(500)
        world.place(lat = 51.2)
        world.pass(100)
        assertEquals(listOf(51.1, 51.2), world.places)
    }

    @Test
    fun `a place that comes too soon is sent when its time has come, even if no other follows`() = world { world ->
        world.hold()
        world.place(lat = 51.1)
        world.pass(1_000)
        world.place(lat = 51.2)
        world.pass(1_000)
        world.place(lat = 51.3)
        world.pass(500)
        assertEquals(listOf(51.1), world.places)
        world.pass(1_000)
        assertEquals(listOf(51.1, 51.3), world.places)
        world.pass(60_000)
        assertEquals("and only once", listOf(51.1, 51.3), world.places)
    }

    @Test
    fun `only a parent can end it, and only by its own id`() = world { world ->
        world.hold()
        val sosId = world.sosId
        askToEnd(world, "another", byParent = true)
        askToEnd(world, sosId, byParent = false)
        assertEquals(sosId, world.sosId)
        assertTrue(world.audio.running && world.video.running && world.phone.awake)
        askToEnd(world, sosId, byParent = true)
        assertNull(world.state.active.value)
        assertFalse(world.audio.running || world.video.running || world.service.running || world.phone.awake)
        assertFalse(world.engine.needsService.value)
        assertEquals(LocationMode.IDLE, world.location.mode.value)
        world.pass(120_000)
        assertFalse("nothing comes back to life", world.audio.running || world.video.running)
    }

    @Test
    fun `a new SOS can begin after one has ended`() = world { world ->
        world.hold()
        val first = world.sosId
        askToEnd(world, first, byParent = true)
        world.hold()
        world.pass(1_000)
        assertNotEquals(first, world.sosId)
        assertTrue(world.audio.running && world.engine.needsService.value)
        askToEnd(world, first, byParent = true)
        assertNotNull("the end of the first, arriving twice, does not end the second", world.state.active.value)
    }

    @Test
    fun `an end that arrives before the resume still ends it`() = world(FakeSosState()) { world ->
        world.state.begin(ActiveSos("saved", START, drill = false))
        askToEnd(world, "saved", byParent = true)
        assertNull(world.state.active.value)
        assertFalse(world.audio.running)
    }

    @Test
    fun `leaving the family stops everything`() = world { world ->
        world.hold()
        world.state.end(world.sosId)
        world.pass(1_000)
        assertFalse(world.audio.running || world.video.running || world.phone.awake)
    }

    @Test
    fun `resuming without a saved SOS does nothing at all`() = world { world ->
        world.engine.resume()
        world.pass(60_000)
        assertEquals(emptyList<String>(), world.log)
        assertFalse(world.phone.awake || world.engine.needsService.value)
    }

    @Test
    fun `a restart in any state goes on with the same SOS and one alert`() {
        val moments = mapOf<String, SosWorld.() -> Unit>(
            "at once" to { hold() },
            "while the relay is away" to {
                link.reachable.value = false
                hold()
                pass(5_000)
            },
            "after the texts" to {
                link.reachable.value = false
                hold()
                pass(25_000)
            },
            "while video is failing" to {
                video.atStart = IllegalStateException("no")
                hold()
                pass(9_000)
                video.atStart = null
            },
            "while too hot for video" to {
                hold()
                phone.onStrain?.invoke(Strain(heat = 3))
                pass(1_000)
            },
            "in the middle" to {
                hold()
                pass(60_000)
            },
        )
        for ((name, prepare) in moments) world { world ->
            world.prepare()
            val sosId = world.sosId
            val texts = world.texts.size
            world.restart()
            world.pass(1_000)
            assertEquals(name, sosId, world.sosId)
            assertEquals(name, 1, world.link.sent<Payload.SosStart>().size)
            assertTrue(name, world.audio.running && world.video.running && world.service.running && world.phone.awake)
            assertFalse("$name: the display is left alone", "display off" in world.log)
            world.pass(10_000)
            assertEquals("$name: no text twice", texts, world.texts.size)
            askToEnd(world, sosId, byParent = true)
            assertNull(name, world.state.active.value)
        }
    }

    @Test
    fun `a restart before the alert was queued sends it`() = world { world ->
        world.link.fake.failure = IllegalStateException("not yet")
        world.hold()
        world.link.fake.failure = null
        val sosId = world.sosId
        world.restart()
        assertEquals(sosId, world.link.sent<Payload.SosStart>().single().sosId)
    }

    @Test
    fun `an alert that was never saved is sent again after a restart`() = world { world ->
        world.link.fake.saving = false
        world.hold()
        world.restart()
        val alerts = world.link.sent<Payload.SosStart>()
        assertEquals(2, alerts.size)
        assertEquals("the parents see one SOS", 1, alerts.map { it.sosId }.distinct().size)
    }

    @Test
    fun `the real state file carries it across a restart even when the disk is full`() {
        val dir = File(folder.root, "sos")
        world(SosStateFile(dir, FakeProblems())) { world ->
            world.hold()
            val sosId = world.sosId
            world.restart(SosStateFile(dir, FakeProblems()))
            assertEquals(sosId, world.sosId)
            assertTrue(world.audio.running)
            askToEnd(world, sosId, byParent = true)
            assertNull(SosStateFile(dir, FakeProblems()).active.value)
        }
        File(folder.root, "blocked").writeText("")
        world(SosStateFile(File(folder.root, "blocked"), FakeProblems())) { world ->
            world.hold()
            world.pass(100)
            world.assertAlertAndPlacesGo()
        }
    }

    @Test
    fun `with the relay away for hours it texts, thins the path and keeps recording`() = world { world ->
        world.link.reachable.value = false
        world.link.fake.state.value = LinkState.Waiting(LinkState.Reason.NO_CONNECTION)
        world.place()
        world.hold()
        world.pass(19_000)
        assertEquals(0, world.texts.size)
        world.pass(2_000)
        assertEquals(world.numbers, world.texts.map { it.first })
        assertTrue(StatusProblem.SOS_NOT_RECEIVED_BY_RELAY in world.problems.current.value)
        val hours = 6
        repeat(hours * 3_600) { second ->
            world.place(lat = 51.5 + second * 1e-5)
            world.pass(1_000)
        }
        assertTrue(world.audio.running && world.video.running)
        val points = world.link.sent<Payload.SosLocation>().size
        assertTrue("$points points", points in hours * 60..hours * 360 + 2)
        assertTrue("${world.texts.size} texts", world.texts.size in hours * 2 * 2..(hours * 4 + 2) * 2)
        world.link.reachable.value = true
        world.pass(1_000)
        assertEquals(emptySet<StatusProblem>(), world.problems.current.value)
        val texts = world.texts.size
        world.place(lat = 60.0)
        world.pass(3_600_000)
        assertEquals("no text once the relay has it", texts, world.texts.size)
        assertEquals(1, world.link.sent<Payload.SosStart>().size)
    }

    @Test
    fun `heat stops video and then sound, and they come back`() = world { world ->
        world.hold()
        val strain = checkNotNull(world.phone.onStrain)
        strain(Strain(heat = 3))
        world.pass(100)
        assertTrue(world.audio.running && !world.video.running)
        assertTrue(StatusProblem.SOS_VIDEO_FAILED in world.problems.current.value)
        strain(Strain(heat = 4))
        world.pass(100)
        assertFalse(world.audio.running || world.video.running)
        world.assertAlertAndPlacesGo()
        strain(Strain(heat = 0))
        world.pass(100)
        assertTrue(world.audio.running && world.video.running)
        assertEquals(emptySet<StatusProblem>(), world.problems.current.value)
    }

    @Test
    fun `places go at most every three seconds`() = world { world ->
        world.hold()
        repeat(60) {
            world.place(lat = 51.0 + it * 1e-4)
            world.pass(1_000)
        }
        assertEquals("the first at once, and the last one three seconds after the one before", 21, world.link.sent<Payload.SosLocation>().size)
        runCurrent()
    }
}
