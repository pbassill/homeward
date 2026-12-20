package io.github.pbassill.homeward.sos

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.telephony.SmsManager
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.location.SystemFixes
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSmsManager

/** The parts that talk to Android, as far as Robolectric can stand in for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [PhonePartsTest.SplittingSmsManager::class])
class PhonePartsTest {
    /** Robolectric has no text service to ask how to split a long text. */
    @Implements(SmsManager::class)
    class SplittingSmsManager : ShadowSmsManager() {
        @Suppress("unused")
        @Implementation
        fun divideMessage(text: String): ArrayList<String> = ArrayList(text.chunked(150))
    }

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun textWith(result: Int): Boolean = runBlocking {
        val sending = async { SmsTexts(app).send("+447700900123", "word ".repeat(60)) }
        yield()
        val sent = shadowOf(app.getSystemService(SmsManager::class.java)).lastSentMultipartTextMessageParams
        assertEquals("+447700900123", sent.destinationAddress)
        sent.sentIntents.forEach { it.send(app, result, null) }
        shadowOf(Looper.getMainLooper()).idle()
        sending.await()
    }

    @Test
    fun `a text counts as sent only when the network took every part`() {
        assertTrue(textWith(Activity.RESULT_OK))
        assertFalse(textWith(SmsManager.RESULT_ERROR_NO_SERVICE))
    }

    @Test
    fun `the text says who, where, when and how sure, and whether it is practice`() {
        val family = FakeFamily.of(Role.CHILD)
        val wording = TextWording(app, family)
        val loc = Loc(51.500701, -0.124601, 12.6, at = 1_768_399_200_000, src = "gps", battery = 40)
        val real = wording.textFor(SosRef("a", START, drill = false), loc)
        assertTrue(real, real.startsWith("SOS from Child 1.") && "51.50070, -0.12460, within 12 m" in real && "40%" in real)
        assertTrue(wording.textFor(SosRef("a", START, drill = true), loc).startsWith("PRACTICE ONLY"))
        assertTrue("does not know where it is" in wording.textFor(SosRef("a", START, drill = false), null))
        family.info.value = family.info.value?.let { it.copy(self = it.self.copy(name = null)) }
        assertTrue("before the first unlock", "a child's phone" in wording.textFor(SosRef("a", START, drill = false), null))
    }

    @Test
    fun `the numbers come from the newest policy`() = runTest {
        val stores = FakeStores()
        val numbers = SosNumbers(stores)
        fun policy(version: Long, vararg to: String) =
            Incoming("i", Peer("p", Role.PARENT, null), "me", START, START, Payload.SetPolicy(Policy(version, START, sosSms = to.toList())))
        numbers.onPolicy(policy(2, "+447700900123", "+447700900123"))
        assertEquals(listOf("+447700900123"), numbers.current)
        numbers.onPolicy(policy(1, "+447700900456"))
        assertEquals(listOf("+447700900123"), SosNumbers(stores).current)
        stores.full = true
        numbers.onPolicy(policy(3))
        assertEquals("used even if it could not be saved", emptyList<String>(), numbers.current)
    }

    @Test
    fun `places come from Android's own providers`() {
        val fixes = SystemFixes(app)
        assertEquals(StatusProblem.LOCATION_PERMISSION_MISSING, fixes.request(LocationMode.SOS) {})
        assertNull(fixes.lastKnown())
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadow = shadowOf(manager)
        shadow.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadow.setLocationEnabled(true)
        val got = mutableListOf<Loc>()
        assertNull(fixes.request(LocationMode.SOS, got::add))
        val here = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 51.5
            longitude = -0.12
            accuracy = 7f
            time = START
            elapsedRealtimeNanos = 1
        }
        shadow.simulateLocation(here)
        shadowOf(Looper.getMainLooper()).idle()
        val loc = got.single()
        assertEquals(listOf(51.5, -0.12, 7.0), listOf(loc.lat, loc.lon, loc.acc))
        assertEquals(START, loc.at)
        assertTrue(loc.isValid())
        fixes.stop()
        shadow.setLocationEnabled(false)
        assertEquals(StatusProblem.LOCATION_OFF, fixes.request(LocationMode.SOS) {})
    }
}
