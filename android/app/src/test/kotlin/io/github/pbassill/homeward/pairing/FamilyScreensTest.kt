package io.github.pbassill.homeward.pairing

import android.app.Notification
import android.app.NotificationManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.ParentTestApp
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.FamilyChange
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.contract.fakes.staysLoud
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.HomewardTheme
import io.github.pbassill.homeward.ui.LocalGraph
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Changing the family, and hearing that it has changed. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = ParentTestApp::class)
class FamilyScreensTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<ParentTestApp>()
    private val graph = app.graph
    private var answer = OwnerCheck.Answer.REFUSED
    private var asked = 0

    private object Nav : Navigator {
        override val argument: String? = null
        override fun open(route: String, argument: String?) = Unit
        override fun back() = Unit
    }

    private fun show(content: @Composable () -> Unit) {
        val check = OwnerCheck { _, _, onAnswer ->
            asked++
            onAnswer(answer)
        }
        compose.setContent {
            HomewardTheme {
                CompositionLocalProvider(LocalGraph provides graph, LocalOwnerCheck provides check) { Surface { content() } }
            }
        }
        compose.waitForIdle()
    }

    private fun text(id: Int, vararg arguments: Any) = app.getString(id, *arguments)

    private fun count(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun press(id: Int) {
        compose.onAllNodesWithText(text(id)).onFirst().performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun pressInDialog(id: Int) {
        compose.onAllNodesWithText(text(id)).onLast().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `no pairing code is shown without the PIN`() {
        graph.pairing.states = listOf(AddPhoneState.ShowCode("{}", graph.clock.now() + 600_000))
        show { AddPhoneScreen(Nav) }
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("Child 3")
        press(R.string.add_phone_show)
        assertEquals(0, count(text(R.string.add_phone_scan)))
        assertEquals(1, count(text(R.string.owner_refused)))
        answer = OwnerCheck.Answer.NO_SCREEN_LOCK
        press(R.string.add_phone_show)
        assertEquals(0, count(text(R.string.add_phone_scan)))
        assertEquals(1, count(text(R.string.owner_no_lock)))
        answer = OwnerCheck.Answer.CONFIRMED
        press(R.string.add_phone_show)
        assertEquals(1, count(text(R.string.add_phone_scan)))
        assertEquals(3, asked)
    }

    @Test
    fun `nobody is removed and nobody leaves without the PIN`() {
        val before = graph.family.info.value!!.everyone.size
        show { FamilyScreen(Nav) }
        press(R.string.remove)
        pressInDialog(R.string.remove)
        assertEquals(before, graph.family.info.value!!.everyone.size)
        press(R.string.leave)
        pressInDialog(R.string.leave)
        assertFalse(graph.pairing.left)
        answer = OwnerCheck.Answer.CONFIRMED
        press(R.string.remove)
        pressInDialog(R.string.remove)
        assertEquals(before - 1, graph.family.info.value!!.everyone.size)
        press(R.string.leave)
        pressInDialog(R.string.leave)
        assertTrue(graph.pairing.left)
    }

    private fun FakeFamily.change(role: Role, added: Boolean = true) = info.update {
        val family = checkNotNull(it)
        val phone = Peer(Ids.random(), role, "Phone 5")
        family.copy(changes = family.changes + FamilyChange(phone, added, family.parents.first(), graph.clock.now()))
    }

    @Test
    fun `a change of the family is shown until somebody has seen it`() {
        graph.family.change(Role.PARENT)
        show { FamilyScreen(Nav) }
        assertEquals(1, count("Phone 5 was added as a parent by Parent 1"))
        press(R.string.family_change_seen)
        assertEquals(0, count("Phone 5 was added"))
        assertTrue(graph.family.info.value!!.changes.isEmpty())
    }

    private val notices = app.getSystemService(NotificationManager::class.java)

    private fun said() = notices.activeNotifications.map { it.notification.extras.getString(Notification.EXTRA_TEXT).orEmpty() }

    private fun TestScope.told(graph: FakeGraph) {
        backgroundScope.launch { FamilyChangeNotices(app, graph).run() }
        runCurrent()
    }

    @Test
    fun `a parent is notified of every change, until it has been seen`() = runTest {
        val graph = FakeGraph(backgroundScope, Role.PARENT)
        told(graph)
        graph.family.change(Role.PARENT)
        graph.family.change(Role.CHILD, added = false)
        runCurrent()
        assertEquals(2, said().size)
        val shown = notices.activeNotifications.map { it.notification }
        assertTrue(shown.all(::staysLoud))
        assertEquals("each on its own", 2, shown.map { it.group }.toSet().size)
        assertTrue(said().any { it.startsWith("Phone 5 was removed by Parent 1") })
        graph.family.acknowledge(checkNotNull(graph.family.info.value).changes)
        runCurrent()
        assertEquals(emptyList<String>(), said())
    }

    @Test
    fun `a child is told of a new parent, but not during an SOS`() = runTest {
        val graph = FakeGraph(backgroundScope, Role.CHILD)
        told(graph)
        graph.sosState.active.value = ActiveSos(Ids.random(), 1, drill = false)
        graph.family.change(Role.CHILD)
        graph.family.change(Role.PARENT)
        runCurrent()
        assertEquals(emptyList<String>(), said())
        graph.sosState.active.value = null
        runCurrent()
        assertTrue(said().single().startsWith("Phone 5 was added as a parent"))
    }

}
