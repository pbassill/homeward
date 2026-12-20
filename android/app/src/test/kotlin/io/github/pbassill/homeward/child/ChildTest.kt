package io.github.pbassill.homeward.child

import android.app.NotificationManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.fakes.FakeLink
import io.github.pbassill.homeward.contract.fakes.staysLoud
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.Schedule
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.sos.ChildApp
import io.github.pbassill.homeward.sos.START
import io.github.pbassill.homeward.sos.SosActivity
import io.github.pbassill.homeward.ui.HomewardTheme
import io.github.pbassill.homeward.ui.LocalGraph
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = ChildApp::class)
class ChildTest {
    @get:Rule
    val compose = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<ChildApp>()
    private val graph = app.fake
    private val notices = app.getSystemService(NotificationManager::class.java)
    private val parent get() = graph.family.info.value!!.parents.first()

    private object NoNavigator : Navigator {
        override val argument: String? = null
        override fun open(route: String, argument: String?) = Unit
        override fun back() = Unit
    }

    private fun show() = compose.setContent {
        CompositionLocalProvider(LocalGraph provides graph) { HomewardTheme { ChildHome(NoNavigator) } }
    }

    private fun message(text: String = "Dinner is ready", seen: Boolean = false) =
        Message(Ids.random(), parent.id, Address.ALL, text, urgent = false, sentAt = START, receivedAt = START, seenHere = seen)

    private fun incoming(message: Message, receivedAt: Long = START) =
        Incoming(message.id, parent, Address.ALL, START, receivedAt, Payload.Broadcast(message.text))

    // The screen

    @Test
    fun `a message stays until the child has got it`() {
        val message = message()
        graph.messages.messages.value = listOf(message)
        show()
        compose.onNodeWithText("Dinner is ready").assertIsDisplayed()
        compose.onNodeWithText("Parent 1").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.child_got_it)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(message.id), graph.messages.seen)
        graph.messages.messages.value = listOf(message.copy(seenHere = true))
        compose.onNodeWithText("Dinner is ready").assertDoesNotExist()
    }

    @Test
    fun `nothing on the screen changes during an SOS`() {
        show()
        fun screen() = compose.onRoot().printToString(Int.MAX_VALUE)
        val before = screen()
        graph.sosState.begin(ActiveSos(Ids.random(), START, drill = false))
        for (problem in listOf(StatusProblem.SOS_AUDIO_FAILED, StatusProblem.SOS_VIDEO_FAILED, StatusProblem.SOS_NOT_RECEIVED_BY_RELAY, StatusProblem.LOCATION_NO_FIX)) {
            graph.problems.set(problem, true)
        }
        compose.mainClock.advanceTimeBy(60_000)
        assertEquals(before, screen())
    }

    @Test
    fun `I'm OK sends a check-in, or word of safety during an SOS, and looks the same`() {
        show()
        fun press(): String {
            compose.onNodeWithText(app.getString(R.string.child_ok)).performScrollTo().performClick()
            compose.waitForIdle()
            return compose.onNode(hasScrollAction()).printToString(Int.MAX_VALUE)
        }
        val before = press()
        assertTrue(graph.link.payloads.last() is Payload.CheckIn)
        val sosId = Ids.random()
        graph.sosState.begin(ActiveSos(sosId, START, drill = false))
        val during = press()
        assertEquals(Payload.SosSafe(sosId), graph.link.payloads.last())
        assertEquals(before, during)
        assertEquals("it does not end the SOS", sosId, graph.sosState.active.value?.sosId)
    }

    @Test
    fun `I'm OK says when it has not gone yet, and when it failed`() {
        show()
        graph.link.accepting = false
        compose.onNodeWithText(app.getString(R.string.child_ok)).performScrollTo().performClick()
        compose.onNode(hasText(app.getString(R.string.child_ok_waiting))).assertExists()
        graph.link.failure = IllegalStateException("no keys")
        compose.onNodeWithText(app.getString(R.string.child_ok)).performScrollTo().performClick()
        compose.onNode(hasText(app.getString(R.string.child_ok_failed))).assertExists()
    }

    @Test
    fun `the SOS button only opens the SOS screen`() {
        show()
        compose.onNodeWithText(app.getString(R.string.child_sos)).performScrollTo().performClick()
        assertEquals(SosActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
        assertNull(graph.sosState.active.value)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `no number of messages pushes the SOS button off the screen`() {
        graph.messages.messages.value = List(6) { message("Message $it") }
        show()
        compose.onNodeWithText(app.getString(R.string.child_sos)).assertIsDisplayed()
    }

    // Internet

    private val london = ZoneId.of("Europe/London")
    private val bedtime = Policy(
        4, START, schedules = listOf(Schedule(Ids.random(), "Bedtime", (1..7).toList(), "20:00", "07:00")),
    )

    private fun at(text: String) = Instant.parse(text).toEpochMilli()

    private fun health(filter: FilterState?, version: Long = 4) = GuardHealth(true, filter, version, emptySet())

    @Test
    fun `says when the internet changes`() {
        val afternoon = at("2026-01-14T15:00:00Z")
        val on = internetNow(health(FilterState.ON), bedtime, afternoon)
        assertEquals(InternetNow(true, Instant.parse("2026-01-14T20:00:00Z").atZone(london), Day.TODAY), on)
        val evening = at("2026-01-14T21:00:00Z")
        val off = internetNow(health(FilterState.BLOCKED), bedtime, evening)
        assertEquals(InternetNow(false, Instant.parse("2026-01-15T07:00:00Z").atZone(london), Day.TOMORROW), off)
        val longOff = bedtime.copy(blockUntil = at("2026-01-20T12:00:00Z"))
        assertEquals(Day.LATER, internetNow(health(FilterState.BLOCKED), longOff, evening).day)
    }

    @Test
    fun `claims no more than it knows`() {
        val afternoon = at("2026-01-14T15:00:00Z")
        assertEquals(InternetNow(null), internetNow(health(null), bedtime, afternoon))
        assertEquals("no policy", InternetNow(true), internetNow(health(FilterState.ON), null, afternoon))
        assertEquals("another version is in force", InternetNow(true), internetNow(health(FilterState.ON, 3), bedtime, afternoon))
        assertEquals("the guard disagrees", InternetNow(false), internetNow(health(FilterState.BLOCKED), bedtime, afternoon))
    }

    // Notifications

    @Test
    fun `a new message is shown, and goes away once it is seen`() {
        val message = message()
        app.startFeature()
        graph.clock.wall = START
        MessageNotices(app, graph).onBroadcast(incoming(message))
        val shown = notices.activeNotifications.single()
        assertEquals("Dinner is ready", shown.notification.extras.getString("android.text"))
        assertTrue("it may sound", staysLoud(shown.notification))
        graph.messages.messages.value = listOf(message.copy(seenHere = true))
        app.pass(1)
        assertEquals(0, notices.activeNotifications.size)
    }

    @Test
    fun `a message sounds although another is still showing`() {
        graph.clock.wall = START
        MessageNotices(app, graph).run {
            onBroadcast(incoming(message()))
            onBroadcast(incoming(message("Time to come in")))
        }
        val shown = notices.activeNotifications.map { it.notification }
        assertEquals(2, shown.size)
        assertTrue(shown.all(::staysLoud))
        assertEquals("each on its own", 2, shown.map { it.group }.toSet().size)
    }

    @Test
    fun `an old message makes no sound`() {
        graph.clock.wall = START
        MessageNotices(app, graph).onBroadcast(incoming(message(), receivedAt = START - 86_400_000))
        assertEquals(android.app.Notification.GROUP_ALERT_SUMMARY, notices.activeNotifications.single().notification.groupAlertBehavior)
    }

    @Test
    fun `no notification appears during an SOS, and what was missed appears quietly after it`() {
        app.startFeature()
        val sosId = Ids.random()
        val message = message("Where are you?")
        graph.sosState.begin(ActiveSos(sosId, START, drill = false))
        app.pass(1)
        graph.messages.messages.value = listOf(message)
        MessageNotices(app, graph).onBroadcast(incoming(message))
        assertEquals(emptyList<String?>(), notices.activeNotifications.map { it.tag })
        graph.sosState.end(sosId)
        app.pass(1)
        val shown = notices.activeNotifications.single()
        assertEquals(message.id, shown.tag)
        assertEquals(android.app.Notification.GROUP_ALERT_SUMMARY, shown.notification.groupAlertBehavior)
    }

    // Status

    private fun statuses() = graph.link.payloads.filterIsInstance<Payload.Status>().map { it.status }

    @Test
    fun `the parents hear what is wrong when it changes, and every half hour`() {
        graph.guard.health.value = health(FilterState.BLOCKED).copy(problems = setOf(StatusProblem.VPN_NOT_RUNNING))
        app.startFeature()
        app.pass(3_001)
        val first = statuses().single()
        assertEquals(FilterState.BLOCKED, first.filter)
        assertEquals(4, first.policyVersion)
        assertTrue("VPN_NOT_RUNNING" in first.problems)
        graph.problems.set(StatusProblem.STORAGE_LOW, true)
        app.pass(3_001)
        assertEquals(2, statuses().size)
        assertTrue("STORAGE_LOW" in statuses().last().problems)
        app.pass(30 * 60_000)
        assertEquals(3, statuses().size)
    }

    @Test
    fun `a filter nobody can vouch for is not claimed`() {
        assertEquals(FilterState.OFF, conditionOf(health(null), emptySet()).filter)
    }

    @Test
    fun `a status that cannot be sent is tried again`() {
        graph.link.failure = IllegalStateException("not now")
        app.startFeature()
        app.pass(5_000)
        assertFalse(graph.link.sent.any { it.isStatus() })
        graph.link.failure = null
        app.pass(60_000)
        assertTrue(graph.link.sent.any { it.isStatus() })
    }

    @Test
    fun `every end is answered, even one that changes nothing here`() {
        app.startFeature()
        app.pass(3_001)
        val before = statuses().size
        repeat(2) { again ->
            val end = Incoming(Ids.random(), parent, graph.family.info.value!!.self.id, START, START, Payload.SosEnd(Ids.random(), START))
            graph.scope.launch { ChildFeature.handlers(graph).getValue(PayloadType.SOS_END).handle(end) }
            app.pass(100)
            assertEquals("a parent's phone may have missed the last answer", before + 1 + again, statuses().size)
            assertNull(statuses().last().sos)
        }
    }

    private fun FakeLink.Sent.isStatus() = payload is Payload.Status
}
