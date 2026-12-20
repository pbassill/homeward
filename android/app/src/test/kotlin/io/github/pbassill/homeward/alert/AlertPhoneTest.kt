package io.github.pbassill.homeward.alert

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.staysLoud
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.abs

/** What the alert asks of Android. Robolectric answers, so this shows what is asked and not what a phone does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AlertPhoneTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val family = FakeFamily.of(Role.PARENT)
    private val child = family.info.value!!.children[0]
    private val clock = FakeClock()
    private val notices = AlertNotices(context, family, clock)
    private val alert = Alert(Ids.random(), child.id, 1_000, 1_000, locations = listOf(loc(2_000)))

    private fun active(summary: Boolean) =
        manager.activeNotifications.filter { (it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) == summary }

    private fun summaries() = active(summary = true)

    private fun shownFor(key: String?) = active(summary = false).single { key == null || it.tag == key }

    private fun shown(): Notification = shownFor(null).notification

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()

    private fun Notification.actionTitles() = actions.map { it.title.toString() }

    @Test
    fun `a new alert asks for the whole screen and shows no place on the lock screen`() {
        notices.show(alert, acknowledged = false, insistent = false)
        val notice = shown()
        assertNotNull(notice.fullScreenIntent)
        assertTrue("another notice of ours may be showing", staysLoud(notice))
        assertEquals(Notification.CATEGORY_ALARM, notice.category)
        assertEquals(AlertNotices.CHANNEL, notice.channelId)
        assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertFalse(notice.text().contains("51.5"))
        assertTrue(context.getString(R.string.alert_dial) in notice.actionTitles())
        val channel = manager.getNotificationChannel(AlertNotices.CHANNEL)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    }

    /** Whether the next call asks Android for the screen anew, which it does only for a notification that was not there. */
    private fun asksAgain(after: Long, show: () -> Unit): Boolean {
        clock.advance(after)
        val before = shown()
        show()
        return shown() !== before
    }

    @Test
    fun `an alert has a complete group, so that Android leaves it alone`() {
        val over = { notices.ended(alert.copy(endedAt = 3_000), byThisPhone = true, quietly = false) }
        val seen = { notices.show(alert, acknowledged = true, insistent = false) }
        for (after in listOf(seen, over)) {
            notices.show(alert, acknowledged = false, insistent = false)
            val summary = summaries().single().notification
            assertEquals(shown().group, summary.group)
            assertEquals("it makes no sound of its own", Notification.GROUP_ALERT_CHILDREN, summary.groupAlertBehavior)
            assertNull(summary.fullScreenIntent)
            after()
            assertEquals("nothing is left behind", 0, summaries().size)
        }
        notices.showSealed(insistent = false)
        assertEquals(shown().group, summaries().single().notification.group)
    }

    @Test
    fun `when one alert is answered, the notification of the other begins to sound again`() {
        val other = alert.copy(sosId = Ids.random())
        val both = listOf(alert, other)
        both.forEach { notices.show(it, acknowledged = false, insistent = true) }
        val endings = listOf(
            { notices.show(alert, acknowledged = true, insistent = true) },
            { notices.ended(alert.copy(endedAt = 3_000), byThisPhone = true, quietly = false) },
        )
        for (answer in endings) {
            notices.show(alert, acknowledged = false, insistent = true)
            answer()
            val before = shownFor(other.key).notification
            val look = { notices.show(other, acknowledged = false, insistent = true) }
            look()
            assertTrue("Android would mute it this soon", shownFor(other.key).notification === before)
            clock.advance(5_000)
            look()
            val again = shownFor(other.key).notification
            assertTrue("it is posted again", again !== before)
            assertEquals("and may sound", 0, again.flags and Notification.FLAG_ONLY_ALERT_ONCE)
            clock.advance(5_000)
            look()
            assertTrue("once is enough", shownFor(other.key).notification === again)
        }
    }

    @Test
    fun `while nobody has answered and the display is dark, it asks for the screen again`() {
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        val sealed = { notices.showSealed(insistent = false) }
        val unseen = { notices.show(alert, acknowledged = false, insistent = false) }
        for (show in listOf(unseen, sealed)) {
            manager.cancelAll()
            power.turnScreenOn(false)
            show()
            assertFalse("the first one has a moment to work", asksAgain(5_000, show))
            assertTrue(asksAgain(15_000, show))
            assertNotNull(shown().fullScreenIntent)
            assertFalse("not at every look", asksAgain(5_000, show))
            assertTrue(asksAgain(15_000, show))
            power.turnScreenOn(true)
            assertFalse("somebody can see it", asksAgain(60_000, show))
        }
        manager.cancelAll()
        power.turnScreenOn(false)
        val seen = { notices.show(alert, acknowledged = true, insistent = false) }
        seen()
        assertFalse("somebody has answered", asksAgain(60_000, seen))
    }

    @Test
    fun `before the unlock it says only what is known, on the channel and the screen for an SOS`() {
        notices.showSealed(insistent = true)
        val notice = shown()
        assertEquals(AlertNotices.CHANNEL, notice.channelId)
        assertTrue(notice.flags and Notification.FLAG_INSISTENT != 0)
        assertTrue("another notice of ours may be showing", staysLoud(notice))
        assertEquals(UnlockActivity::class.java.name, shadowOf(notice.fullScreenIntent).savedIntent.component?.className)
        notices.hideSealed()
        assertEquals(0, manager.activeNotifications.size)

        val all = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(
                (PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE).toLong(),
            ),
        ).activities!!
        assertTrue("Android must be able to open it", all.single { it.name == UnlockActivity::class.java.name }.directBootAware)
    }

    @Test
    fun `the notification rings by itself when the siren cannot`() {
        notices.show(alert, acknowledged = false, insistent = true)
        assertTrue(shown().flags and Notification.FLAG_INSISTENT != 0)
        notices.show(alert, acknowledged = true, insistent = true)
        assertEquals(0, shown().flags and Notification.FLAG_INSISTENT)
    }

    @Test
    fun `once seen it holds the place for a call and hides it from the lock screen`() {
        notices.show(alert, acknowledged = true, insistent = false)
        val notice = shown()
        assertNull(notice.fullScreenIntent)
        assertTrue(notice.text().contains("51.50740, -0.12780"))
        assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
        assertFalse(notice.publicVersion.text().contains("51.5"))
    }

    @Test
    fun `a drill says so and offers no 999`() {
        notices.show(alert.copy(drill = true), acknowledged = false, insistent = false)
        assertTrue(shown().extras.getString(Notification.EXTRA_TITLE)!!.startsWith("DRILL"))
        assertFalse(context.getString(R.string.alert_dial) in shown().actionTitles())
    }

    @Test
    fun `the end replaces the alert`() {
        notices.show(alert, acknowledged = false, insistent = false)
        assertTrue(notices.isShowing(alert.key))
        notices.ended(alert.copy(endedAt = 3_000, endedBy = family.info.value!!.others[0].id), byThisPhone = false, quietly = false)
        assertFalse(notices.isShowing(alert.key))
        assertEquals(AlertNotices.CHANNEL_OVER, shown().channelId)
        assertEquals("Ended by Parent 2", shown().extras.getString(Notification.EXTRA_TEXT))
        assertTrue(staysLoud(shown()))
    }

    @Test
    fun `the siren plays on the alarm stream and puts the volume back`() {
        val audio = context.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, 2, 0)
        val siren = AlarmSiren(context)
        siren.start()
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), audio.getStreamVolume(AudioManager.STREAM_ALARM))
        siren.stop()
        assertEquals(2, audio.getStreamVolume(AudioManager.STREAM_ALARM))
    }

    @Test
    fun `the tone is loud and repeats without a click`() {
        val samples = SirenTone.samples()
        assertEquals(SirenTone.RATE, samples.size)
        assertTrue(samples.max() > Short.MAX_VALUE * 0.9)
        val steepest = samples.toList().zipWithNext { a, b -> abs(a - b) }.max()
        assertTrue(abs(samples.last() - samples.first()) <= steepest)
    }

    @Test
    fun `999 only ever fills in the dialler`() {
        assertEquals(Intent.ACTION_DIAL, Dialler.intent().action)
        assertEquals("tel:999", Dialler.intent().dataString)
        assertTrue(Dialler.open(context))
        assertEquals(Intent.ACTION_DIAL, shadowOf(context as Application).nextStartedActivity.action)

        val asked = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            .requestedPermissions!!.toSet()
        for (call in listOf(Manifest.permission.CALL_PHONE, Manifest.permission.CALL_PRIVILEGED, Manifest.permission.ANSWER_PHONE_CALLS)) {
            assertFalse(call, call in asked)
        }
        assertTrue(Manifest.permission.USE_FULL_SCREEN_INTENT in asked)
        assertTrue(Manifest.permission.ACCESS_NOTIFICATION_POLICY in asked)
    }

    @Test
    fun `no other app can open the alert screen`() {
        val all = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong())).activities!!
        assertFalse(all.single { it.name == AlertActivity::class.java.name }.exported)
    }
}
