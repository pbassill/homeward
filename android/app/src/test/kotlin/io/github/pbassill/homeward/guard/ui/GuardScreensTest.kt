package io.github.pbassill.homeward.guard.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Guard
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.contract.fakes.FakeGuard
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.CodeResult
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.guard.ManualSetting
import io.github.pbassill.homeward.guard.SetupState
import io.github.pbassill.homeward.ui.HomewardTheme
import io.github.pbassill.homeward.ui.LocalGraph
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val CODE = "0123-4567-89AB-CDEF"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GuardScreensTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val guard = SetupGuard()
    private val fakes = FakeGraph(MainScope(), Role.CHILD)
    private val opened = mutableListOf<String>()
    private val navigator = object : Navigator {
        override val argument: String? = null
        override fun open(route: String, argument: String?) {
            opened += route
        }

        override fun back() = Unit
    }

    private class SetupGuard(private val base: FakeGuard = FakeGuard()) : Guard by base, GuardSetup {
        override val health = base.health
        override val setup = MutableStateFlow(SetupState(active = true))
        val codes = mutableListOf<String>()
        var releaseResult: ReleaseResult = ReleaseResult.Released

        override suspend fun release(recoveryCode: String): ReleaseResult {
            codes += recoveryCode
            if (releaseResult == ReleaseResult.Released) setup.value = setup.value.copy(released = true)
            return releaseResult
        }

        override suspend fun newRecoveryCode() = CODE

        override suspend fun confirmRecoveryCode(typed: String): Boolean {
            if (typed == CODE) setup.value = setup.value.copy(recoverySaved = true)
            return typed == CODE
        }

        override suspend fun confirmBrowser(browserVersion: String?) = Unit
        override suspend fun setManual(setting: ManualSetting, done: Boolean) {
            setup.value = setup.value.copy(manualDone = setup.value.manualDone + setting)
        }

        override suspend fun lockDown() = true
        override suspend fun undoLockDown(code: String) = CodeResult.Right
    }

    private fun show(content: @Composable () -> Unit) {
        val graph = object : Graph by fakes {
            override val guard: Guard get() = this@GuardScreensTest.guard
        }
        compose.setContent { HomewardTheme { CompositionLocalProvider(LocalGraph provides graph, content = content) } }
    }

    private fun text(id: Int, vararg args: Any) = compose.onNodeWithText(context.getString(id, *args))

    @Test
    fun `the overview tells the truth and leads to each step`() {
        guard.health.value = GuardHealth(true, FilterState.OFF, 3, setOf(StatusProblem.WEB_FILTER_UNCONFIRMED))
        show { ParentsScreen(navigator) }
        text(R.string.guard_internet_unfiltered).assertIsDisplayed()
        text(R.string.guard_problem_web_unconfirmed).performScrollTo().assertIsDisplayed()
        for (step in listOf(R.string.guard_recovery_title, R.string.guard_manual_title, R.string.guard_browser_title, R.string.guard_lockdown_title)) {
            text(step).performScrollTo().performClick()
        }
        assertEquals(listOf(GuardRoutes.RECOVERY, GuardRoutes.MANUAL, GuardRoutes.BROWSER, GuardRoutes.LOCK_DOWN), opened)
    }

    @Test
    fun `the recovery code is shown once and must be typed back`() {
        show { RecoveryScreen(navigator) }
        text(R.string.guard_recovery_make).performClick()
        compose.onNodeWithText(CODE).assertIsDisplayed()
        text(R.string.guard_recovery_written).performScrollTo().performClick()
        compose.onNodeWithText(CODE).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("WRONG")
        text(R.string.guard_recovery_confirm).performScrollTo().performClick()
        text(R.string.guard_recovery_mismatch).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `lock down is not offered until the code is saved`() {
        show { LockDownScreen(navigator) }
        text(R.string.guard_lockdown_needs_code).performScrollTo().assertIsDisplayed()
        // The page has the same title, so this looks for something that can be pressed.
        compose.onNode(hasText(context.getString(R.string.guard_lockdown_button)) and hasClickAction()).assertDoesNotExist()
        text(R.string.guard_recovery_title).performScrollTo().performClick()
        assertEquals(listOf(GuardRoutes.RECOVERY), opened)
    }

    @Test
    fun `the browser cannot be confirmed without looking`() {
        show { BrowserCheckScreen(navigator) }
        text(R.string.guard_browser_confirm).performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun `each manual setting can be ticked`() {
        show { ManualSettingsScreen() }
        for (title in listOf(R.string.guard_manual_lock, R.string.guard_manual_updates)) text(title).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(setOf(ManualSetting.SCREEN_LOCK, ManualSetting.UPDATES), guard.setup.value.manualDone)
    }

    @Test
    fun `release asks once more and then uses the code`() {
        guard.releaseResult = ReleaseResult.WrongCode(65_000)
        show { ReleaseScreen() }
        compose.onNode(hasSetTextAction()).performTextInput(CODE)
        text(R.string.guard_release_button).performScrollTo().performClick()
        assertTrue(guard.codes.isEmpty())
        text(R.string.guard_release_confirm).assertIsDisplayed()
        compose.onAllNodes(hasText(context.getString(R.string.guard_release_button)))[1].performClick()
        compose.waitForIdle()
        assertEquals(listOf(CODE), guard.codes)
        text(R.string.guard_release_wrong, "01:05").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `everything the guard can report has words for it`() {
        val others = setOf(
            StatusProblem.LOCATION_NO_FIX, StatusProblem.BATTERY_SAVER_ON, StatusProblem.CLOCK_WRONG, StatusProblem.SOS_AUDIO_FAILED,
            StatusProblem.SOS_VIDEO_FAILED, StatusProblem.SOS_SMS_FAILED, StatusProblem.SOS_NOT_RECEIVED_BY_RELAY, StatusProblem.STORAGE_LOW,
            StatusProblem.STORAGE_DAMAGED, StatusProblem.KEYS_UNAVAILABLE, StatusProblem.RELAY_STORAGE_FULL, StatusProblem.ROSTER_OUT_OF_DATE,
        )
        for (problem in StatusProblem.entries - others) assertNotNull(problem.name, textFor(problem))
    }
}
