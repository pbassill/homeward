package io.github.pbassill.homeward.parent

import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.AlertHistoryScreen
import io.github.pbassill.homeward.alert.ParentTestApp
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.parent.internet.InternetScreen
import io.github.pbassill.homeward.parent.internet.NumbersScreen
import io.github.pbassill.homeward.parent.internet.SitesScreen
import io.github.pbassill.homeward.parent.internet.TimesScreen
import io.github.pbassill.homeward.ui.HomewardTheme
import io.github.pbassill.homeward.ui.LocalGraph
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The parent's screens against fakes, pressed as a parent would press them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = ParentTestApp::class)
class ParentScreensTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<ParentTestApp>()
    private val graph = app.graph
    private val book = ParentParts.of(app, graph).policies
    private val children = graph.family.info.value!!.children
    private val now = graph.clock.now()

    private class Nav(override val argument: String? = null) : Navigator {
        val opened = mutableListOf<Pair<String, String?>>()
        override fun open(route: String, argument: String?) {
            opened += route to argument
        }

        override fun back() = Unit
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            HomewardTheme { CompositionLocalProvider(LocalGraph provides graph) { Surface { content() } } }
        }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg arguments: Any) = app.getString(id, *arguments)

    private fun press(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    /** The buttons of a dialog stay where they are. */
    private fun confirm(id: Int) {
        compose.onNodeWithText(text(id)).performClick()
        compose.waitForIdle()
    }

    private fun count(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun type(label: Int, text: String) {
        compose.onNode(hasSetTextAction().and(androidx.compose.ui.test.hasText(text(label)))).performScrollTo().performTextInput(text)
        compose.waitForIdle()
    }

    private fun sentTo(child: String): List<Policy> =
        graph.link.sent.filter { it.to == child }.mapNotNull { (it.payload as? Payload.SetPolicy)?.policy }

    private fun fromOtherParent(child: String, policy: Policy) = runBlocking {
        val other = graph.family.info.value!!.others[0]
        book.receive(Incoming(Ids.random(), other, Address.PARENTS, now, now, Payload.PolicyCopy(child, policy)))
    }

    @Test
    fun `home tells what is known and what is not`() {
        val status = PhoneStatus(now, 0, FilterState.ON, listOf("LOCATION_OFF", "SOMETHING_NEW"), 64, "1")
        graph.peerStates.states.value = mapOf(children[0].id to PeerState(now, status, now))
        graph.link.state.value = LinkState.Waiting(LinkState.Reason.NO_CONNECTION)
        show { HomeScreen(Nav()) }
        assertEquals(1, count("64%"))
        assertEquals(1, count(text(R.string.parent_problem_location_off)))
        assertEquals(1, count("SOMETHING_NEW"))
        assertEquals("the second child's phone has never been heard", 1, count(text(R.string.parent_never_heard)))
        assertEquals(1, count("This phone may miss an SOS"))
    }

    @Test
    fun `off until goes to both children and keeps their other rules`() {
        runBlocking { book.save(children[0].id, book.current(children[0].id), book.current(children[0].id).copy(strictDns = true)) }
        show { InternetScreen(Nav()) }
        press(text(R.string.parent_off_until_button))
        press("30 minutes")
        confirm(R.string.parent_until_confirm)
        val sent = children.map { sentTo(it.id).last() }
        assertEquals(listOf(now + 30 * 60_000, now + 30 * 60_000), sent.map { it.blockUntil })
        assertEquals(listOf(true, false), sent.map { it.strictDns })
        press(text(R.string.parent_back_to_times))
        assertNull(sentTo(children[0].id).last().blockUntil)
    }

    @Test
    fun `one child can be chosen and the install window is a time`() {
        show { InternetScreen(Nav()) }
        compose.onAllNodesWithText("Child 2").onFirst().performClick()
        press(text(R.string.parent_installs_allow))
        press("60 minutes")
        confirm(R.string.parent_until_confirm)
        assertTrue(sentTo(children[0].id).isEmpty())
        assertEquals(now + 3_600_000, sentTo(children[1].id).single().installsUntil)
    }

    @Test
    fun `an overruled change is shown and can be put back`() {
        val child = children[0].id
        runBlocking { book.save(child, book.current(child), book.current(child).copy(strictDns = true)) }
        fromOtherParent(child, Policy(5, now, categories = listOf("news")))
        show { InternetScreen(Nav()) }
        assertEquals(1, count("Parent 2 has saved newer rules"))
        press(text(R.string.parent_overruled_back))
        val rules = sentTo(child).last()
        assertEquals(Triple(6L, true, listOf("news")), Triple(rules.version, rules.strictDns, rules.categories))
        assertEquals(0, count("Parent 2 has saved newer rules"))
    }

    @Test
    fun `an overruled change is on the home screen too`() {
        val child = children[0].id
        runBlocking { book.save(child, book.current(child), book.current(child).copy(strictDns = true)) }
        fromOtherParent(child, Policy(5, now, categories = listOf("news")))
        show { HomeScreen(Nav()) }
        assertEquals(1, count("Child 1: Parent 2 has saved newer rules"))
    }

    @Test
    fun `rules that have not arrived cannot be changed until the parent chooses to`() {
        val child = children[0]
        val status = PhoneStatus(now, 7, FilterState.ON, emptyList(), 64, "1")
        graph.peerStates.states.value = mapOf(child.id to PeerState(now, status, now))
        show { InternetScreen(Nav()) }
        assertEquals(1, count(text(R.string.parent_rules_behind, "Child 1")))
        assertEquals(0, count(text(R.string.parent_off_until_button)))
        press(text(R.string.parent_rules_start_over))
        compose.onAllNodesWithText(text(R.string.parent_rules_start_over)).onLast().performClick()
        compose.waitForIdle()
        assertEquals(0, count(text(R.string.parent_rules_behind, "Child 1")))
        assertEquals(1, count(text(R.string.parent_off_until_button)))
    }

    @Test
    fun `both parents changing one thing is asked about and not decided`() {
        val child = children[0].id
        show { NumbersScreen(Nav(child)) }
        type(R.string.parent_numbers_field, "07700 900123")
        press(text(R.string.parent_numbers_add))
        fromOtherParent(child, Policy(3, now, sosSms = (1..4).map { "+44770090010$it" }))
        compose.waitForIdle()
        assertEquals("what was typed is still there", 1, count(text(R.string.parent_sites_remove, "+447700900123")))
        press(text(R.string.parent_rules_save))
        assertTrue(sentTo(child).isEmpty())
        assertEquals(1, count(text(R.string.parent_clash_title)))
        confirm(R.string.parent_clash_mine)
        assertEquals(listOf("+447700900123"), sentTo(child).single().sosSms)
        assertEquals(4L, sentTo(child).single().version)
    }

    @Test
    fun `a number that cannot be texted is refused`() {
        show { NumbersScreen(Nav(children[0].id)) }
        type(R.string.parent_numbers_field, "12345")
        press(text(R.string.parent_numbers_add))
        assertEquals(1, count(text(R.string.parent_number_bad)))
    }

    @Test
    fun `websites are checked as they are added and unreviewed ones are marked`() {
        show { SitesScreen(Nav(children.joinToString(",") { it.id })) }
        assertEquals(1, count(text(R.string.parent_sites_unreviewed)))
        compose.onAllNodesWithText(text(R.string.parent_sites_show)).onFirst().performScrollTo().performClick()
        assertTrue(count(text(R.string.parent_site_unreviewed)) > 1)

        // The first field is the extra websites, the second the blocked ones.
        val field = compose.onAllNodes(hasSetTextAction()).onFirst()
        val add = compose.onAllNodesWithText(text(R.string.parent_sites_add)).onFirst()
        for ((typed, problem) in listOf("not a site" to R.string.parent_site_not_domain, "192.0.2.1" to R.string.parent_site_ip)) {
            field.performScrollTo().performTextInput(typed)
            add.performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(typed, 1, count(text(problem)))
            field.performTextReplacement("")
        }
        field.performTextInput("https://www.Example.org/games?x=1")
        add.performScrollTo().performClick()
        press(text(R.string.parent_rules_save))
        children.forEach { assertTrue(sentTo(it.id).single().allowDomains.single().endsWith("example.org")) }
        assertEquals(0, count(text(R.string.parent_rules_unsaved)))
    }

    @Test
    fun `a time that is added shows in the preview and is kept until it is saved`() {
        val child = children[0].id
        show { TimesScreen(Nav(child)) }
        assertEquals(1, count(text(R.string.parent_preview_always_on)))
        press(text(R.string.parent_times_add))
        press(text(R.string.done))
        assertEquals(0, count(text(R.string.parent_preview_always_on)))
        assertTrue(count("00:00 to 07:00") >= 4)
        assertEquals(1, count(text(R.string.parent_rules_unsaved)))
        assertTrue(sentTo(child).isEmpty())
        press(text(R.string.parent_rules_save))
        assertEquals("20:00", sentTo(child).single().schedules.single().start)
    }

    @Test
    fun `the history shows a recording that no alert mentioned and deletes it when told to twice`() {
        graph.mediaDownload.contents[MediaItem(1, Ids.random(), children[0].id, MediaTrack.AUDIO, 0, now, 4)] = ByteArray(4)
        show { AlertHistoryScreen(Nav()) }
        assertEquals(1, count(text(R.string.alert_recordings_no_alert)))
        press(text(R.string.alert_delete))
        assertEquals(1, graph.mediaDownload.contents.size)
        compose.onAllNodesWithText(text(R.string.alert_delete)).fetchSemanticsNodes().let { assertEquals(2, it.size) }
        compose.onAllNodesWithText(text(R.string.alert_delete))[1].performClick()
        compose.waitForIdle()
        assertTrue(graph.mediaDownload.contents.isEmpty())
    }

    @Test
    fun `the key is never shown again once it is saved`() {
        show { SettingsScreen(Nav()) }
        type(R.string.parent_key_label, "TESTKEY1")
        press(text(R.string.parent_key_save))
        assertEquals("TESTKEY1", ParentParts.of(app, graph).settings.value.value.what3wordsKey)
        assertEquals(1, count(text(R.string.parent_key_have)))
        assertEquals(0, count("TESTKEY1"))
        press(text(R.string.parent_key_remove))
        assertNull(ParentParts.of(app, graph).settings.value.value.what3wordsKey)
    }
}
