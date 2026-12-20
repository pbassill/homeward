package io.github.pbassill.homeward.device

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.UserManager
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.AdminReceiver
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.guard.device.Protections
import io.github.pbassill.homeward.guard.vpn.HomewardVpnService
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val policy get() = app.getSystemService(DevicePolicyManager::class.java)
private val users get() = app.getSystemService(UserManager::class.java)
private val admin get() = ComponentName(app, AdminReceiver::class.java)
private val everyRestriction get() = Protections.restrictions + Protections.INSTALLS

/** Whatever happens, these stay as they are (ARCHITECTURE 2). */
private val neverRestricted = listOf(
    UserManager.DISALLOW_SHARE_LOCATION,
    UserManager.DISALLOW_OUTGOING_CALLS,
    UserManager.DISALLOW_SMS,
)

/** The emulator is Device Owner but in no family. It joins one as a child's phone, and locks itself down. */
@OrderedStep
class ChildSetUp {
    private val expected = setOf(
        // An emulator has no Vanadium, so nobody can set it up or check it.
        StatusProblem.WEB_FILTER_NOT_APPLIED,
        StatusProblem.WEB_FILTER_UNCONFIRMED,
        // The last step of set-up would turn off the USB debugging that this run depends on.
        StatusProblem.NOT_LOCKED_DOWN,
    )

    @Test
    fun givesItselfWhatItNeedsAndLocksTheRest() = runBlocking {
        val graph = app.graph
        assertTrue("dpm made it Device Owner", policy.isDeviceOwnerApp(app.packageName))

        val parent = OtherPhone(app, "parent", this)
        parent.pairing.createFamily(argument("relay"), argument("setupToken"), "Parent 1")
        parent.pairing.add(Role.CHILD, "Child 1") { graph.pairing.join(it) }

        val setUp = graph.guard as GuardSetup
        val code = checkNotNull(setUp.newRecoveryCode())
        assertTrue(setUp.confirmRecoveryCode(code))
        Handover.put("recovery-code", code)
        graph.guard.recheck()
        val health = graph.guard.health
        waitUntil(60, { "the guard reports ${health.value}" }) {
            (health.value.problems - expected).isEmpty() && health.value.filter == FilterState.ON
        }
        androidAgrees()

        val now = System.currentTimeMillis()
        val off = Policy(version = 1, updatedAt = now, blockUntil = now + TWELVE_HOURS)
        val on = Policy(version = 2, updatedAt = now + 1)
        Handover.put("internet-off.json", parent.seal(Payload.SetPolicy(off), parent.child))
        Handover.put("internet-on.json", parent.seal(Payload.SetPolicy(on), parent.child))
        Handover.put("message-1.json", parent.seal(Payload.Broadcast("Dinner is ready"), Address.CHILDREN))
        Handover.put("message-2.json", parent.seal(Payload.Broadcast("Time to come in"), Address.CHILDREN))
        Handover.put("token", parent.token())
        coroutineContext.cancelChildren()
    }

    /** Asked of Android, not of the guard. */
    private fun androidAgrees() {
        for (permission in Protections.permissions.keys) {
            assertEquals(permission, PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(permission))
            assertEquals(
                "$permission cannot be taken away",
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                policy.getPermissionGrantState(admin, app.packageName, permission),
            )
        }
        assertTrue(app.getSystemService(LocationManager::class.java).isLocationEnabled)
        for (restriction in everyRestriction) assertTrue(restriction, users.hasUserRestriction(restriction))
        for (restriction in neverRestricted) assertFalse(restriction, users.hasUserRestriction(restriction))
        assertFalse("the camera works", policy.getCameraDisabled(null))
        assertTrue(policy.isUninstallBlocked(admin, app.packageName))
        assertEquals(listOf(app.packageName), policy.getUserControlDisabledPackages(admin))
        assertNotNull("the lock screen says who manages this phone", policy.deviceOwnerLockScreenInfo)
        assertEquals(app.packageName, policy.getAlwaysOnVpnPackage(admin))
    }

    private companion object {
        const val TWELVE_HOURS = 12 * 3_600_000L
    }
}

/**
 * Reads, as a parent, what the child's phone sent while it ran by itself: with its display off from `darkFrom` to
 * `darkTo`, and after run.py had killed it at `killedAt`.
 */
@OrderedStep
class ChildEvidence {
    @Test
    fun everyRecordingIsSealedAndPlaysToItsEnd() = runBlocking {
        val parent = OtherPhone(app, "parent", this)
        val sosId = argument("sosId")
        val darkFrom = argument("darkFrom").toLong()
        val darkTo = argument("darkTo").toLong()
        val killedAt = argument("killedAt").toLong()
        // First, so that run.py can end the SOS whatever this test finds.
        Handover.put("sos-end.json", parent.seal(Payload.SosEnd(sosId, System.currentTimeMillis()), parent.child))
        Handover.put("token", parent.token())

        val said = parent.received()
        val start = said.filterIsInstance<Payload.SosStart>().single()
        assertEquals("one hold of the button is one SOS, whatever happened after it", sosId, start.sosId)
        assertFalse(start.drill)
        assertTrue("the parents can follow", said.any { it is Payload.SosLocation && it.sosId == sosId })

        val items = parent.recordings.list(sosId)
        for (track in listOf(MediaTrack.AUDIO, MediaTrack.AV)) {
            val mine = items.filter { it.track == track }
            val dark = mine.filter { it.startedAt >= darkFrom && it.startedAt + SEGMENT_MILLIS <= darkTo }
            assertTrue("$track with the display off: ${dark.size}", dark.size >= 2)
            assertTrue("$track after the app was killed", mine.any { it.startedAt > killedAt })
            assertEquals("no number is used twice", mine.size, mine.distinctBy { it.seq }.size)
            assertSealed(parent, mine.first())
            for (item in mine) assertPlays(item, parent.recordings.open(item), whole = item in dark)
        }
        coroutineContext.cancelChildren()
    }

    private suspend fun assertSealed(parent: OtherPhone, item: MediaItem) {
        val atTheRelay = parent.sealedBytes(item).toString(Charsets.ISO_8859_1)
        assertTrue("PROTOCOL 8.4", atTheRelay.startsWith("HWM1"))
        val opened = parent.recordings.open(item).toString(Charsets.ISO_8859_1)
        assertTrue("every MP4 says this near its beginning", MP4_SIGN in opened.take(LOOK_AT))
        assertFalse("the relay cannot see that it is one", MP4_SIGN in atTheRelay.take(LOOK_AT))
    }

    private fun assertPlays(item: MediaItem, recording: ByteArray, whole: Boolean) {
        val name = "${item.track} ${item.seq}"
        val decoded = try {
            Playback.decode(recording)
        } catch (e: Exception) {
            throw AssertionError("$name cannot be played", e)
        }
        val kinds = decoded.map { it.mime.substringBefore('/') }.toSet()
        assertEquals(name, if (item.track == MediaTrack.AV) setOf("audio", "video") else setOf("audio"), kinds)
        for (track in decoded) {
            assertTrue("$name has no ${track.mime} in it", track.outputs > 0)
            if (whole) assertTrue("$name lasts ${track.lastMicros} us", track.lastMicros >= NEARLY_A_SEGMENT_MICROS)
        }
    }

    private companion object {
        const val SEGMENT_MILLIS = 10_000L
        const val NEARLY_A_SEGMENT_MICROS = 8_000_000L
        const val MP4_SIGN = "ftyp"
        const val LOOK_AT = 1_000
    }
}

/** With the recovery code, the parents take Homeward off. run.py then looks at the phone from outside. */
@OrderedStep
class ChildRelease {
    @Test
    fun nothingIsLeftBehind() = runBlocking {
        val graph = app.graph
        assertTrue(policy.isDeviceOwnerApp(app.packageName))
        assertEquals(ReleaseResult.Released, graph.guard.release(Handover.get("recovery-code")))

        assertFalse(policy.isDeviceOwnerApp(app.packageName))
        for (restriction in everyRestriction + Protections.DEBUGGING + neverRestricted) {
            assertFalse(restriction, users.hasUserRestriction(restriction))
        }
        waitUntil(20, { "the VPN service still runs" }) { HomewardVpnService.running.value == null }
        assertTrue(graph.guard.health.value.released)
    }
}
