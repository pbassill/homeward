package io.github.pbassill.homeward.alert

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.GraphOwner
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.parent.ParentParts
import io.github.pbassill.homeward.parent.ParentSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class ParentTestApp : Application(), GraphOwner {
    override val graph = FakeGraph(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), Role.PARENT)
}

/**
 * The real alert screen and the real alarm loop. The map's native library does not exist on the JVM, so here the
 * map truly fails to start, as it might on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = ParentTestApp::class)
class AlertScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<ParentTestApp>()
    private val graph = app.graph
    private val parts = ParentParts.of(app, graph)
    private val child = graph.family.info.value!!.children[0]
    private val alert = Alert(Ids.random(), child.id, graph.clock.now(), graph.clock.now(), locations = listOf(loc(graph.clock.now())))
    private var scenario: ActivityScenario<AlertActivity>? = null

    @Before
    fun start() = parts.alerts.start()

    @After
    fun close() {
        scenario?.close()
    }

    private fun text(id: Int, vararg arguments: Any) = app.getString(id, *arguments)

    private fun sound(alert: Alert) {
        graph.alerts.alerts.update { all -> listOf(alert) + all.filter { it.key != alert.key } }
        if (scenario == null) scenario = ActivityScenario.launch(AlertActivity.intent(app, alert.key))
        compose.waitForIdle()
    }

    private fun press(id: Int, vararg arguments: Any) {
        compose.onNodeWithText(text(id, *arguments)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun count(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun count(id: Int, vararg arguments: Any) = count(text(id, *arguments))

    @Test
    fun `an SOS can be seen acknowledged and ended while map player and what3words all fail`() {
        graph.mediaDownload.failure = LinkException.Reason.OFFLINE
        runBlocking { parts.settings.update { ParentSettings(what3wordsKey = "not a key") } }
        sound(alert)
        assertEquals(1, count(R.string.alert_title_sos, child.name!!))
        assertFalse(parts.alerts.isAcknowledged(alert))
        // Nothing that could fail is even started while the siren sounds.
        assertEquals(0, count(R.string.alert_map))
        assertEquals(0, count(R.string.alert_recording_title))

        press(R.string.parent_place_words_tab)
        press(R.string.alert_acknowledge)
        assertTrue(parts.alerts.isAcknowledged(alert))
        assertEquals(listOf(alert.sosId), graph.alerts.seen)
        compose.waitUntil(10_000) { count(R.string.parent_map_failed) == 1 && count(R.string.alert_media_offline) == 1 }
        assertEquals(1, count(R.string.parent_words_refused))

        press(R.string.alert_end)
        compose.onNodeWithText(text(R.string.alert_end_now)).assertIsNotEnabled()
        assertTrue(graph.alerts.alerts.value.single().isActive)
        compose.onNodeWithText(text(R.string.alert_end_certain, child.name!!)).performClick()
        compose.onNodeWithText(text(R.string.alert_end_now)).assertIsEnabled().performClick()
        compose.waitForIdle()
        assertFalse(graph.alerts.alerts.value.single().isActive)
        assertEquals(1, count(R.string.alert_banner_over))
    }

    @Test
    fun `the two kinds of place are never on screen together`() {
        sound(alert)
        val coordinates = "51.50740, -0.12780"
        assertEquals(1, count(coordinates))
        assertEquals(0, count(R.string.parent_words_website))
        press(R.string.parent_place_words_tab)
        assertEquals(0, count(coordinates))
        assertEquals(0, count(R.string.parent_place_grid))
        assertEquals(1, count(R.string.parent_words_website))
        press(R.string.parent_words_website)
        assertEquals("https://what3words.com/51.507400,-0.127800", shadowOf(app).nextStartedActivity.dataString)
    }

    @Test
    fun `a drill is marked and cannot open the dialler`() {
        sound(alert.copy(drill = true))
        assertEquals(1, count(R.string.alert_banner_drill))
        assertEquals(1, count(R.string.alert_call_drill))
        assertEquals(0, count(R.string.alert_dial))
    }

    @Test
    fun `the 999 button fills in the dialler and quiets the siren`() {
        sound(alert)
        assertEquals(1, count("is in danger and is NOT with me"))
        press(R.string.alert_dial)
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_DIAL, started.action)
        assertEquals("tel:999", started.dataString)
        assertTrue(parts.alerts.isAcknowledged(alert))
    }

    @Test
    fun `the dialler on the notification is refused for a drill`() {
        graph.alerts.alerts.value = listOf(alert.copy(drill = true))
        scenario = ActivityScenario.launch(AlertActivity.intent(app, alert.key, dial = true))
        compose.waitForIdle()
        val started = generateSequence { shadowOf(app).nextStartedActivity }.map { it.action }.toList()
        assertFalse(Intent.ACTION_DIAL in started)
        assertFalse(parts.alerts.isAcknowledged(alert))
    }

    @Test
    fun `a locked phone cannot end an SOS`() {
        sound(alert)
        press(R.string.alert_acknowledge)
        shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setKeyguardLocked(true)
        press(R.string.alert_end)
        assertEquals(0, count(R.string.alert_end_now))
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        compose.waitForIdle()
        assertEquals(1, count(R.string.alert_end_now))
    }

    @Test
    fun `it shows who has seen it and a place from before the SOS is called that`() {
        val parent2 = graph.family.info.value!!.others[0]
        graph.peerStates.states.value =
            mapOf(child.id to io.github.pbassill.homeward.contract.PeerState(1, location = loc(graph.clock.now() - 600_000)))
        sound(alert.copy(locations = emptyList()))
        assertEquals(2, count(R.string.alert_not_seen))
        assertEquals(1, count(R.string.alert_place_before))
        sound(alert.copy(locations = emptyList(), seenBy = setOf(parent2.id)))
        assertEquals(1, count(R.string.alert_not_seen))
        assertEquals(1, count(R.string.alert_seen))
    }

    @Test
    fun `a second child's SOS comes before the one that has been seen`() {
        sound(alert)
        press(R.string.alert_acknowledge)
        val child2 = graph.family.info.value!!.children[1]
        sound(alert.copy(sosId = Ids.random(), child = child2.id))
        assertEquals(1, count(R.string.alert_title_sos, child2.name!!))
        assertEquals("the new one waits for an answer", 0, count(R.string.alert_switch, child.name!!))
        press(R.string.alert_acknowledge)
        press(R.string.alert_switch, child.name!!)
        assertEquals(1, count(R.string.alert_title_sos, child.name!!))
        assertEquals(0, count(R.string.alert_acknowledge))
    }
}
