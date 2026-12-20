package io.github.pbassill.homeward.device

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import io.github.pbassill.homeward.alert.Dialler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nothing here opens the dialler or places a call. It only asks Android who would answer. */
class DiallerTest {
    @Test
    fun androidHasADiallerForWhatTheButtonAsks() {
        val intent = Dialler.intent()
        assertEquals("it fills in the number, and leaves the call to the parent", Intent.ACTION_DIAL, intent.action)
        assertEquals("tel", intent.scheme)
        // Asked through the shell, because Android hides other apps from this one, though it would open them.
        val answer = shell("cmd package resolve-activity --brief -a ${Intent.ACTION_DIAL} -d tel:$ORDINARY_NUMBER")
        assertTrue("nothing answers for an ordinary number: $answer", answer.lines().any { component.matches(it.trim()) })
    }

    @Test
    fun thisAppCannotPlaceACall() {
        for (permission in listOf(Manifest.permission.CALL_PHONE, "android.permission.CALL_PRIVILEGED")) {
            assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(permission))
        }
    }

    private fun shell(command: String): String {
        val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { it.readText() }
    }

    private companion object {
        val component = Regex("""[\w.]+/[\w.$]+""")

        /** From the numbers that Ofcom keeps for drama. It belongs to nobody. */
        const val ORDINARY_NUMBER = "+441632960123"
    }
}
