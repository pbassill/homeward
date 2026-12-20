package io.github.pbassill.homeward.child

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.core.protocol.StatusProblem
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BatterySaverWatchTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val problems = FakeProblems()

    private fun turn(on: Boolean) {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(on)
        app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `parents are told while Battery Saver is on, also if it was on before`() {
        turn(true)
        BatterySaverWatch(app, problems).start()
        assertEquals(setOf(StatusProblem.BATTERY_SAVER_ON), problems.current.value)
        turn(false)
        assertEquals(emptySet<StatusProblem>(), problems.current.value)
        turn(true)
        assertEquals(setOf(StatusProblem.BATTERY_SAVER_ON), problems.current.value)
    }
}
