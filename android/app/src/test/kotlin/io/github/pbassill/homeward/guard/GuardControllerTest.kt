package io.github.pbassill.homeward.guard

import android.Manifest
import android.os.UserManager
import io.github.pbassill.homeward.contract.ApplyResult
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.device.Protections
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.guard.recovery.RecoveryCode
import io.github.pbassill.homeward.guard.vpn.AlwaysOn
import io.github.pbassill.homeward.guard.vpn.TunnelMode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardControllerTest {
    private val steps = mutableListOf<String>()
    private val clock = FakeClock()
    private val problems = FakeProblems()
    private val stores = FakeStores()
    private val store = stores.open("guard-state", StoreArea.DEVICE, GuardState.serializer(), GuardState())
    private val device = FakeDevice(steps)
    private val vpn = FakeVpn(steps)
    private val alarm = FakeAlarm()
    private val ordinary = Policy(version = 1, updatedAt = 0, allowDomains = listOf("example.org"))

    private fun TestScope.guard(family: FakeFamily = FakeFamily.of(Role.CHILD)) = GuardController(
        family, clock, problems, store, device, vpn, alarm,
        work = StandardTestDispatcher(testScheduler),
        hashCode = { RecoveryCode.hash(it, rounds = 10) },
    )

    /** What is left to report on a phone where everything worked but no parent has done their part yet. */
    private val untilSetUp = setOf(
        StatusProblem.RECOVERY_CODE_NOT_SAVED,
        StatusProblem.WEB_FILTER_UNCONFIRMED,
        StatusProblem.NOT_LOCKED_DOWN,
    )

    private suspend fun GuardController.setUp(): String {
        val code = checkNotNull(newRecoveryCode())
        assertTrue(confirmRecoveryCode(code))
        confirmBrowser("159")
        assertTrue(lockDown())
        return code
    }

    @Test
    fun `a new child phone is protected before any policy has come`() = runTest {
        val guard = guard()
        guard.recheck()
        assertEquals(Protections.restrictions.toSet() + Protections.INSTALLS, device.restrictions)
        assertTrue(device.permissions.containsAll(Protections.permissions.keys))
        assertEquals(FilterState.ON, guard.health.value.filter)
        assertEquals(untilSetUp, guard.health.value.problems)
        assertEquals(untilSetUp, problems.current.value)
        assertEquals(emptyList<String>(), device.settings.getValue(BrowserPolicy.VANADIUM)["URLAllowlist"])
    }

    @Test
    fun `calls, texts, the camera and sharing a location are never restricted`() = runTest {
        guard().apply { recheck() }.setUp()
        val forbidden = setOf(
            UserManager.DISALLOW_OUTGOING_CALLS,
            UserManager.DISALLOW_SMS,
            UserManager.DISALLOW_SHARE_LOCATION,
            UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS,
            UserManager.DISALLOW_CONFIG_WIFI,
            UserManager.DISALLOW_UNMUTE_MICROPHONE,
        )
        assertEquals(emptySet<String>(), device.restrictions intersect forbidden)
    }

    @Test
    fun `Private DNS is turned off before it is locked, and bedtime comes before everything slower`() = runTest {
        guard().apply(ordinary.copy(blockUntil = clock.now() + 60_000))
        assertTrue(steps.indexOf("-private dns") < steps.indexOf("+" + UserManager.DISALLOW_CONFIG_PRIVATE_DNS))
        assertTrue(steps.indexOf("always on, lockdown") < steps.indexOf("+location"))
    }

    @Test
    fun `every protection that fails is reported by name`() = runTest {
        // The board is also written by `location/`, which must be left to clear its own.
        val sharedWithLocation = setOf(StatusProblem.LOCATION_OFF, StatusProblem.LOCATION_PERMISSION_MISSING)
        val expected = mapOf(
            Manifest.permission.ACCESS_FINE_LOCATION to StatusProblem.LOCATION_PERMISSION_MISSING,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION to StatusProblem.BACKGROUND_LOCATION_PERMISSION_MISSING,
            Manifest.permission.CAMERA to StatusProblem.CAMERA_PERMISSION_MISSING,
            Manifest.permission.RECORD_AUDIO to StatusProblem.MICROPHONE_PERMISSION_MISSING,
            Manifest.permission.POST_NOTIFICATIONS to StatusProblem.NOTIFICATION_PERMISSION_MISSING,
            Manifest.permission.SEND_SMS to StatusProblem.SMS_PERMISSION_MISSING,
            "location" to StatusProblem.LOCATION_OFF,
            "automatic time" to StatusProblem.RESTRICTION_NOT_APPLIED,
            "uninstall block" to StatusProblem.UNINSTALL_NOT_BLOCKED,
            "force stop block" to StatusProblem.FORCE_STOP_NOT_BLOCKED,
            "private dns" to StatusProblem.PRIVATE_DNS_NOT_OFF,
            Protections.INSTALLS to StatusProblem.INSTALL_BLOCK_NOT_APPLIED,
            BrowserPolicy.VANADIUM to StatusProblem.WEB_FILTER_NOT_APPLIED,
            "org.example.game" to StatusProblem.WEB_FILTER_NOT_APPLIED,
        ) + Protections.restrictions.associateWith { StatusProblem.RESTRICTION_NOT_APPLIED }
        val guard = guard()
        for ((step, problem) in expected) {
            device.restrictions.clear()
            device.refusing.clear()
            device.refusing += step
            guard.recheck()
            assertEquals(step, untilSetUp + problem, guard.health.value.problems)
            assertEquals(step, untilSetUp + setOf(problem) - sharedWithLocation, problems.current.value)
        }
        device.refusing.clear()
        guard.recheck()
        assertEquals("cleared once it works", untilSetUp, problems.current.value)
    }

    @Test
    fun `other facts about the phone are reported too`() = runTest {
        val guard = guard()
        device.batteryExempt = false
        device.sensors = false
        device.browser = false
        alarm.allowed = false
        guard.apply(ordinary.copy(blockUntil = clock.now() + 60_000))
        val extra = setOf(
            StatusProblem.BATTERY_OPTIMISED,
            StatusProblem.SENSOR_GRANTS_NOT_ALLOWED,
            StatusProblem.WEB_FILTER_NOT_APPLIED,
            StatusProblem.POLICY_ALARM_NOT_SET,
        )
        assertEquals(untilSetUp + extra, guard.health.value.problems)
    }

    @Test
    fun `without Device Owner nothing is touched and parents are told`() = runTest {
        device.owner = false
        val guard = guard()
        assertEquals(ApplyResult.FAILED, guard.apply(ordinary))
        assertEquals(setOf(StatusProblem.NOT_DEVICE_OWNER), guard.health.value.problems)
        assertFalse(guard.health.value.deviceOwner)
        assertNull(guard.health.value.filter)
        assertTrue(steps.isEmpty())
    }

    @Test
    fun `a parent's phone, or one in no family, is left alone`() = runTest {
        for (family in listOf(FakeFamily.of(Role.PARENT), FakeFamily(null))) {
            val guard = guard(family)
            guard.recheck()
            guard.onTime()
            assertEquals(ApplyResult.FAILED, guard.apply(ordinary))
            assertTrue(steps.isEmpty())
            assertTrue(problems.current.value.isEmpty())
        }
    }

    @Test
    fun `a policy applies only if it is newer and valid`() = runTest {
        val guard = guard()
        assertEquals(ApplyResult.APPLIED, guard.apply(ordinary.copy(version = 5)))
        assertEquals(ApplyResult.NOT_NEWER, guard.apply(ordinary.copy(version = 5, blockUntil = Long.MAX_VALUE)))
        assertEquals(FilterState.ON, guard.health.value.filter)
        assertEquals(ApplyResult.INVALID, guard.apply(ordinary.copy(version = 6, tz = "Nowhere/Land")))
        assertEquals(5, guard.health.value.policyVersion)
        assertTrue(StatusProblem.POLICY_INVALID in problems.current.value)
        assertEquals(ApplyResult.APPLIED, guard.apply(ordinary.copy(version = 7)))
        assertFalse(StatusProblem.POLICY_INVALID in problems.current.value)
    }

    @Test
    fun `a policy that cannot be saved is still enforced`() = runTest {
        stores.full = true
        val guard = guard()
        assertEquals(ApplyResult.FAILED, guard.apply(ordinary.copy(blockUntil = clock.now() + 60_000)))
        assertEquals(FilterState.BLOCKED, guard.health.value.filter)
    }

    @Test
    fun `the internet goes off and on by the clock, and the alarm follows`() = runTest {
        val guard = guard()
        val end = clock.now() + 3_600_000
        guard.apply(ordinary.copy(blockUntil = end))
        assertEquals(FilterState.BLOCKED, guard.health.value.filter)
        assertEquals(AlwaysOn(ours = true, lockdown = true), vpn.alwaysOn())
        assertFalse(guard.dnsRules.internetOn)
        assertEquals(end, alarm.at)
        assertEquals(end, guard.setup.value.internetChangesAt)
        steps.clear()
        clock.advance(3_600_000)
        guard.onTime()
        assertEquals("nothing else is repeated just because time has passed", listOf("always on", "establish FILTER"), steps)
        assertEquals(FilterState.ON, guard.health.value.filter)
        assertTrue(guard.dnsRules.internetOn)
        assertNull(alarm.at)
    }

    @Test
    fun `a restart during a block keeps the block`() = runTest {
        guard().apply(ordinary.copy(blockUntil = clock.now() + 3_600_000))
        vpn.crash()
        steps.clear()
        val after = guard()
        after.recheck()
        assertEquals(FilterState.BLOCKED, after.health.value.filter)
        assertFalse("lockdown was lifted", "always on" in steps)
    }

    @Test
    fun `while the VPN fails the guard tries again, soon and then less often`() = runTest {
        val guard = guard()
        vpn.refuseTunnel = true
        val waits = List(8) {
            guard.onTime()
            checkNotNull(alarm.at) - clock.now()
        }
        assertEquals(listOf(30_000L, 60_000L, 120_000L), waits.take(3))
        assertEquals(15 * 60_000L, waits.last())
        assertTrue(StatusProblem.VPN_NOT_RUNNING in problems.current.value)
        vpn.refuseTunnel = false
        guard.onTime()
        assertNull(alarm.at)
        assertFalse(StatusProblem.VPN_NOT_RUNNING in problems.current.value)
    }

    @Test
    fun `an install window opens and closes by itself`() = runTest {
        val guard = guard()
        guard.apply(ordinary.copy(installsUntil = clock.now() + 600_000))
        assertFalse(Protections.INSTALLS in device.restrictions)
        assertNotNull(guard.setup.value.installsOpenUntil)
        assertEquals(clock.now() + 600_000, alarm.at)
        clock.advance(600_000)
        guard.onTime()
        assertTrue(Protections.INSTALLS in device.restrictions)
        assertNull(guard.setup.value.installsOpenUntil)
    }

    @Test
    fun `websites reach the browser and other apps, and strict DNS only when asked for`() = runTest {
        val guard = guard()
        guard.apply(ordinary)
        assertEquals(listOf("example.org"), device.settings.getValue(BrowserPolicy.VANADIUM)["URLAllowlist"])
        assertTrue("example.org" in device.settings.getValue("org.example.game")["com.android.browser:URLAllowlist"] as List<*>)
        assertNull(guard.dnsRules.onlyThese)
        guard.apply(ordinary.copy(version = 2, strictDns = true))
        assertEquals(listOf("example.org"), guard.dnsRules.onlyThese?.allow)
    }

    @Test
    fun `a list that is too long keeps the one before, and says so`() = runTest {
        val guard = guard()
        guard.apply(ordinary)
        guard.apply(ordinary.copy(version = 2, allowDomains = (0..1_000).map { "site$it.example.org" }))
        assertEquals(listOf("example.org"), device.settings.getValue(BrowserPolicy.VANADIUM)["URLAllowlist"])
        assertTrue(StatusProblem.WEB_LIST_TOO_LONG in problems.current.value)
        guard.apply(ordinary.copy(version = 3))
        assertFalse(StatusProblem.WEB_LIST_TOO_LONG in problems.current.value)
    }

    @Test
    fun `the resolver's health is reported while the phone is guarded`() = runTest {
        val guard = guard()
        guard.recheck()
        guard.onResolver(false)
        assertTrue(StatusProblem.DNS_RESOLVER_UNREACHABLE in problems.current.value)
        assertTrue(StatusProblem.DNS_RESOLVER_UNREACHABLE in guard.health.value.problems)
        guard.recheck()
        assertTrue(StatusProblem.DNS_RESOLVER_UNREACHABLE in problems.current.value)
        guard.onResolver(true)
        assertEquals(untilSetUp, problems.current.value)
    }

    @Test
    fun `set-up ends with nothing to report, and locks down only after the code is saved`() = runTest {
        val guard = guard()
        guard.recheck()
        assertFalse(guard.lockDown())
        assertFalse(Protections.DEBUGGING in device.restrictions)
        val code = checkNotNull(guard.newRecoveryCode())
        assertFalse("showing a code is not saving it", guard.lockDown())
        assertFalse(guard.confirmRecoveryCode("0000-0000-0000-0000"))
        assertTrue(guard.confirmRecoveryCode(code))
        assertNull("a child cannot replace it", guard.newRecoveryCode())
        guard.confirmBrowser("159")
        assertTrue(guard.lockDown())
        assertTrue(Protections.DEBUGGING in device.restrictions)
        assertEquals(emptySet<StatusProblem>(), guard.health.value.problems)
        assertEquals(emptySet<StatusProblem>(), problems.current.value)
    }

    @Test
    fun `lock down can be undone with the code only`() = runTest {
        val guard = guard()
        val code = guard.setUp()
        assertTrue(guard.undoLockDown("0000-0000-0000-0000") is CodeResult.Wrong)
        assertTrue(Protections.DEBUGGING in device.restrictions)
        clock.advance(5_000)
        assertEquals(CodeResult.Right, guard.undoLockDown(code))
        assertFalse(Protections.DEBUGGING in device.restrictions)
        assertTrue(StatusProblem.NOT_LOCKED_DOWN in problems.current.value)
    }

    @Test
    fun `after the code a new version can be installed for half an hour, whatever happens meanwhile`() = runTest {
        val guard = guard()
        val code = guard.setUp()
        assertTrue(Protections.INSTALLS in device.restrictions)
        assertEquals(CodeResult.Right, guard.undoLockDown(code))
        assertFalse("adb install would be refused", Protections.INSTALLS in device.restrictions)
        assertEquals(clock.now() + 30 * 60_000, guard.setup.value.installsOpenUntil)
        assertEquals(clock.now() + 30 * 60_000, alarm.at)
        clock.advance(20 * 60_000)
        val restarted = guard()
        restarted.recheck()
        assertFalse(Protections.INSTALLS in device.restrictions)
        clock.advance(10 * 60_000)
        restarted.onTime()
        assertTrue("a restart does not make it longer", Protections.INSTALLS in device.restrictions)
        restarted.undoLockDown(code)
        assertTrue(restarted.lockDown())
        assertTrue("locking down closes it", Protections.INSTALLS in device.restrictions)
    }

    @Test
    fun `any browser but Vanadium is switched off and reported, and a release gives it back`() = runTest {
        val guard = guard()
        val code = guard.setUp()
        val other = "org.example.browser"
        device.apps += other
        device.otherBrowsers = setOf(other)
        guard.recheck()
        assertEquals(setOf(other), device.suspended)
        assertEquals(setOf(StatusProblem.OTHER_BROWSER_INSTALLED), problems.current.value)
        assertEquals("in case it could not be switched off", listOf("*"), device.settings.getValue(other)["URLBlocklist"])
        guard.release(code)
        assertEquals(emptySet<String>(), device.suspended)
    }

    @Test
    fun `an update of the browser asks for the check again`() = runTest {
        val guard = guard()
        guard.setUp()
        assertEquals(emptySet<StatusProblem>(), problems.current.value)
        device.browserVersion = "160"
        guard.recheck()
        assertEquals(setOf(StatusProblem.WEB_FILTER_UNCONFIRMED), problems.current.value)
        guard.confirmBrowser("160")
        assertEquals(emptySet<StatusProblem>(), problems.current.value)
    }

    @Test
    fun `the phone says on its lock screen that it is managed, and reports a notice that was switched off`() = runTest {
        val guard = guard()
        val code = guard.setUp()
        assertTrue(device.lockScreenNotice)
        device.noticeVisible = false
        guard.recheck()
        assertEquals(setOf(StatusProblem.MANAGED_NOTICE_HIDDEN), problems.current.value)
        guard.release(code)
        assertFalse(device.lockScreenNotice)
    }

    @Test
    fun `a phone that lost its family is still guarded, and can still be released`() = runTest {
        val family = FakeFamily.of(Role.CHILD)
        val guard = guard(family)
        guard.apply(ordinary)
        val code = guard.setUp()
        family.info.value = null
        val after = guard(family)
        after.recheck()
        assertTrue(after.setup.value.active)
        assertEquals(FilterState.ON, after.health.value.filter)
        assertTrue(Protections.INSTALLS in device.restrictions)
        assertEquals(ReleaseResult.Released, after.release(code))
        assertFalse(device.owner)
    }

    @Test
    fun `release undoes everything, newest first, and gives up Device Owner last`() = runTest {
        val guard = guard()
        guard.apply(ordinary.copy(blockUntil = clock.now() + 3_600_000))
        val code = guard.setUp()
        steps.clear()
        assertEquals(ReleaseResult.Released, guard.release(code.lowercase()))
        assertEquals("-" + Protections.DEBUGGING, steps.first())
        assertEquals("-device owner", steps.last())
        val lifted = steps.filter { it.removePrefix("-") in Protections.restrictions }.map { it.removePrefix("-") }
        assertEquals(Protections.restrictions.reversed(), lifted)
        assertTrue(steps.indexOf("always on off") < steps.indexOf("close tunnel"))
        assertTrue(device.settings.isEmpty())
        assertFalse(device.owner)
        assertNull(alarm.at)
        assertTrue(guard.setup.value.released)
        assertEquals(setOf(StatusProblem.NOT_DEVICE_OWNER), problems.current.value)
    }

    @Test
    fun `nothing is put back after a release`() = runTest {
        val guard = guard()
        guard.recheck()
        guard.release(guard.setUp())
        steps.clear()
        guard.recheck()
        guard.onTime()
        assertEquals(ApplyResult.FAILED, guard.apply(ordinary.copy(version = 9, blockUntil = Long.MAX_VALUE)))
        guard().recheck()
        assertTrue(steps.isEmpty())
    }

    @Test
    fun `an incomplete release keeps control once, and lets go the second time`() = runTest {
        val guard = guard()
        guard.recheck()
        val code = guard.setUp()
        device.refusing += UserManager.DISALLOW_FACTORY_RESET
        assertEquals(ReleaseResult.Incomplete(setOf(StatusProblem.RESTRICTION_NOT_APPLIED)), guard.release(code))
        assertTrue(device.owner)
        guard.recheck()
        assertFalse("the parent's decision stands", Protections.DEBUGGING in device.restrictions)
        assertTrue(StatusProblem.RESTRICTION_NOT_APPLIED in problems.current.value)
        assertTrue(guard.release(code) is ReleaseResult.Incomplete)
        assertFalse(device.owner)
        assertTrue(guard.setup.value.released)
    }

    @Test
    fun `a release that was interrupted carries on by itself`() = runTest {
        guard().recheck()
        store.update { it.copy(release = ReleaseProgress.STARTED) }
        val after = guard()
        after.recheck()
        assertFalse(device.owner)
        assertTrue(after.setup.value.released)
    }

    @Test
    fun `wrong codes are slowed down, even across a restart, and even the right one has to wait`() = runTest {
        val code = guard().setUp()
        assertEquals(ReleaseResult.WrongCode(5_000), guard().release("0000-0000-0000-0000"))
        assertEquals(ReleaseResult.WrongCode(5_000), guard().release(code))
        clock.advance(5_000)
        assertEquals(ReleaseResult.WrongCode(10_000), guard().release("1111-1111-1111-1111"))
        clock.sinceBoot = 1_000 // restarted
        assertEquals(ReleaseResult.WrongCode(9_000), guard().release(code))
        clock.advance(9_000)
        assertEquals(ReleaseResult.Released, guard().release(code))
    }

    @Test
    fun `with no code saved nobody can release the phone`() = runTest {
        val guard = guard()
        guard.recheck()
        assertTrue(guard.release("") is ReleaseResult.WrongCode)
        assertTrue(device.owner)
    }

    @Test
    fun `an unreadable saved policy never stops the rest`() = runTest {
        store.update { it.copy(policy = ordinary.copy(tz = "Nowhere/Land", blockUntil = Long.MAX_VALUE)) }
        val guard = guard()
        guard.recheck()
        assertEquals(TunnelMode.FILTER, vpn.tunnel())
        assertTrue(StatusProblem.POLICY_INVALID in problems.current.value)
        assertTrue(Protections.INSTALLS in device.restrictions)
    }
}
