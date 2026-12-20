package io.github.pbassill.homeward.parent.place

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class PlaceTest {
    private val london = Point(51.5074, -0.1278)
    private val nearby = Point(51.50742, -0.12780)
    private val elsewhere = Point(51.5084, -0.1278)

    private fun Point.loc(at: Long = 0) = Loc(lat, lon, 5.0, at = at, src = "gps", battery = 50)

    private fun TestScope.clock() = object : Clock {
        override fun now() = testScheduler.currentTime
        override fun elapsed() = testScheduler.currentTime
    }

    @Test
    fun `distances and circles are right`() {
        assertEquals(343_500.0, Geo.metresBetween(london, Point(48.8566, 2.3522)), 1_000.0)
        assertEquals(0.0, Geo.metresBetween(london, london), 0.0)
        val ring = Geo.circle(london, 50.0)
        assertEquals(ring.first(), ring.last())
        ring.forEach { assertEquals(50.0, Geo.metresBetween(london, it), 0.1) }
    }

    @Test
    fun `coordinates always use a full stop`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("51.50740, -0.12780", Geo.coordinates(london))
        } finally {
            Locale.setDefault(before)
        }
        assertEquals("a position must not end up in a log", "Point", london.toString())
    }

    @Test
    fun `an answer is never shown for another place`() {
        val answer = WordsAnswer(london.loc(), WordsResult.Words("one.two.three"))
        assertEquals(answer.result, answer.at(nearby.loc()))
        assertNull(answer.at(elsewhere.loc()))
    }

    @Test
    fun `old words are offered only for a phone that was there a moment ago`() {
        val answer = WordsAnswer(london.loc(at = 100_000), WordsResult.Words("one.two.three"))
        assertEquals(answer.result, answer.shortlyBefore(elsewhere.loc(at = 109_000)))
        assertNull(answer.shortlyBefore(elsewhere.loc(at = 200_000)))
        assertNull("the clock went back", answer.shortlyBefore(elsewhere.loc(at = 90_000)))
        assertNull(WordsAnswer(london.loc(), WordsResult.Unavailable).shortlyBefore(elsewhere.loc()))
    }

    @Test
    fun `after the wait it asks about the place of that moment`() = runTest {
        val asked = mutableListOf<Point>()
        val finder = WordsFinder(clock()) { place, _ ->
            asked += place
            WordsResult.Words("one.two.three")
        }
        var now = london
        finder.find("KEY1") { now.loc() }
        now = nearby.copy(lat = 51.6)
        backgroundScope.launch { finder.find("KEY1") { now.loc() } }
        runCurrent()
        now = elsewhere
        advanceTimeBy(10_001)
        assertEquals(listOf(london, elsewhere), asked)
    }

    @Test
    fun `requests are few and one place is asked about once`() = runTest {
        val asked = mutableListOf<Pair<Long, Point>>()
        val finder = WordsFinder(clock()) { place, _ ->
            asked += testScheduler.currentTime to place
            WordsResult.Words("one.two.three")
        }
        finder.find("KEY1") { london.loc() }
        finder.find("KEY1") { nearby.loc() }
        assertEquals(1, asked.size)
        finder.find("KEY1") { elsewhere.loc() }
        finder.find("KEY1") { london.loc() }
        assertEquals(listOf(0L to london, 10_000L to elsewhere, 20_000L to london), asked)
    }

    @Test
    fun `while a new place is being asked about the old words are gone`() = runTest {
        val finder = WordsFinder(clock()) { _, _ -> WordsResult.Words("one.two.three") }
        finder.find("KEY1") { london.loc() }
        backgroundScope.launch { finder.find("KEY1") { elsewhere.loc() } }
        runCurrent()
        assertNull(finder.answer.value?.at(elsewhere.loc()))
        advanceTimeBy(10_001)
        assertEquals(WordsResult.Words("one.two.three"), finder.answer.value?.at(elsewhere.loc()))
    }

    @Test
    fun `a refused key is not used again until it changes`() = runTest {
        var asked = 0
        val finder = WordsFinder(clock()) { _, _ -> WordsResult.KeyRefused.also { asked++ } }
        finder.find("KEY1") { london.loc() }
        finder.find("KEY1") { elsewhere.loc() }
        assertEquals(1, asked)
        assertEquals(WordsResult.KeyRefused, finder.answer.value?.at(elsewhere.loc()))
        finder.forget()
        finder.find("KEY1") { elsewhere.loc() }
        assertEquals(2, asked)
    }

    @Test
    fun `a fault in the client is an answer and not a crash`() = runTest {
        val finder = WordsFinder(clock()) { _, _ -> throw IllegalStateException("broken") }
        finder.find("KEY1") { london.loc() }
        assertEquals(WordsResult.Unavailable, finder.answer.value?.at(london.loc()))
    }

    @Test
    fun `the watch lease is renewed before it runs out and stops with the screen`() = runTest {
        val link = FakeLink()
        val screen = launch { WatchLease(link, clock()).keep(listOf("child1", "child2")) }
        runCurrent()
        assertEquals(listOf("child1", "child2"), link.sent.map { it.to })
        advanceTimeBy(WatchLease.RENEW_MILLIS + 1)
        assertEquals(4, link.sent.size)
        assertEquals(WatchLease.RENEW_MILLIS + WatchLease.LEASE_MILLIS, (link.payloads.last() as Payload.Watch).until)
        assertTrue(WatchLease.RENEW_MILLIS * 2 < WatchLease.LEASE_MILLIS)
        screen.cancel()
        advanceTimeBy(600_000)
        assertEquals(4, link.sent.size)
    }

    @Test
    fun `no watch request is queued while offline and a failure does not end the lease`() = runTest {
        val link = FakeLink()
        link.state.value = LinkState.Waiting(LinkState.Reason.NO_CONNECTION)
        backgroundScope.launch { WatchLease(link, clock()).keep(listOf("child1")) }
        advanceTimeBy(200_000)
        assertTrue(link.sent.isEmpty())
        link.failure = IllegalStateException("not unlocked yet")
        link.state.value = LinkState.Connected
        runCurrent()
        link.failure = null
        advanceTimeBy(WatchLease.RENEW_MILLIS + 1)
        assertEquals(1, link.sent.size)
    }
}
