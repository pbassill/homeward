package io.github.pbassill.homeward.guard

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.core.web.WebAllowList
import io.github.pbassill.homeward.guard.device.Protections
import io.github.pbassill.homeward.guard.device.SystemDeviceControls
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.guard.vpn.HomewardVpnService
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The thin layer against Robolectric's imitation of Android. It shows that the right calls are made with the
 * right values. It shows nothing about what a real phone does with them: see docs/DEVICE-TESTS.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidLayerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val policy = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, AdminReceiver::class.java)
    private val device = SystemDeviceControls(context, SystemOwnership(context))

    @Before
    fun makeDeviceOwner() {
        shadowOf(policy).setDeviceOwner(admin)
    }

    @Test
    fun `restrictions go on and come off, and are read back`() {
        for (restriction in Protections.restrictions + Protections.INSTALLS + Protections.DEBUGGING) {
            assertTrue(restriction, device.setRestriction(restriction, true))
            assertTrue(context.getSystemService(UserManager::class.java).hasUserRestriction(restriction))
            assertTrue(restriction, device.setRestriction(restriction, false))
            assertFalse(device.hasRestriction(restriction))
        }
    }

    @Test
    fun `uninstalling is blocked and allowed again`() {
        assertTrue(device.blockUninstall(true))
        assertTrue(policy.isUninstallBlocked(admin, context.packageName))
        assertTrue(device.blockUninstall(false))
        assertFalse(policy.isUninstallBlocked(admin, context.packageName))
    }

    @Test
    fun `the browser gets its settings in the types it expects`() {
        install(BrowserPolicy.VANADIUM)
        val settings = BrowserPolicy.forBrowser(WebAllowList(listOf("example.org"), emptyList()))
        assertTrue(device.setAppSettings(BrowserPolicy.VANADIUM, settings))
        val bundle = policy.getApplicationRestrictions(admin, BrowserPolicy.VANADIUM)
        assertArrayEquals(arrayOf("*"), bundle.getStringArray("URLBlocklist"))
        assertArrayEquals(arrayOf("example.org"), bundle.getStringArray("URLAllowlist"))
        assertEquals(1, bundle.getInt("IncognitoModeAvailability"))
        assertTrue(bundle.getBoolean("ForceGoogleSafeSearch"))
        assertEquals("off", bundle.getString("DnsOverHttpsMode"))
        assertTrue(device.setAppSettings(BrowserPolicy.VANADIUM, emptyMap()))
        assertTrue(policy.getApplicationRestrictions(admin, BrowserPolicy.VANADIUM).isEmpty)
    }

    @Test
    fun `only apps that somebody installed are given website rules`() {
        install("org.example.game", launchable = true)
        install("org.example.system", launchable = true, system = true)
        assertEquals(setOf("org.example.game"), device.installedApps())
        assertTrue(device.isInstalled("org.example.game"))
        assertFalse(device.isInstalled("org.example.missing"))
    }

    @Test
    fun `without Device Owner every change is refused and nothing crashes`() {
        shadowOf(policy).setDeviceOwner(null)
        policy.removeActiveAdmin(admin) // Robolectric refuses nothing to an admin that is still active.
        assertFalse(device.isDeviceOwner())
        assertFalse(device.setRestriction(UserManager.DISALLOW_FACTORY_RESET, true))
        assertFalse(device.blockUninstall(true))
        assertFalse(device.grant(Manifest.permission.CAMERA))
        assertFalse(device.turnPrivateDnsOff())
        assertFalse(device.setAppSettings(BrowserPolicy.VANADIUM, mapOf("DnsOverHttpsMode" to "off")))
    }

    @Test
    fun `the policy alarm is exact, wakes the phone, and can be cancelled`() {
        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        val alarm = SystemPolicyAlarm(context)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertTrue(alarm.set(1_900_000_000_000))
        val set = checkNotNull(alarms.nextScheduledAlarm)
        assertEquals(1_900_000_000_000, set.triggerAtMs)
        assertEquals(AlarmManager.RTC_WAKEUP, set.type)
        assertTrue(set.isAllowWhileIdle)
        alarm.set(1_900_000_000_001)
        alarm.cancel()
        assertNull(alarms.nextScheduledAlarm)
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse("parents are told that it may be late", alarm.set(1_900_000_000_000))
        assertNotNull(alarms.nextScheduledAlarm)
    }

    @Test
    fun `Android can find and start the VPN service, and no other app can`() {
        val match = context.packageManager.queryIntentServices(
            Intent(VpnService.SERVICE_INTERFACE).setPackage(context.packageName),
            PackageManager.ResolveInfoFlags.of(0),
        ).single().serviceInfo
        assertEquals(HomewardVpnService::class.java.name, match.name)
        assertEquals(Manifest.permission.BIND_VPN_SERVICE, match.permission)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED, match.foregroundServiceType)
        assertTrue("found before the first unlock too", match.directBootAware)
        val receiver = context.packageManager.getReceiverInfo(
            ComponentName(context, PolicyReceiver::class.java), PackageManager.ComponentInfoFlags.of(0),
        )
        assertFalse(receiver.exported)
        assertTrue(receiver.directBootAware)
    }

    @Test
    fun `the VPN service goes to the foreground and says it is there`() {
        val service = Robolectric.buildService(HomewardVpnService::class.java).create().startCommand(0, 1)
        assertEquals(service.get(), HomewardVpnService.running.value)
        val notice = shadowOf(service.get()).lastForegroundNotification
        assertEquals(context.getString(io.github.pbassill.homeward.R.string.guard_notice_starting), notice.extras.getString("android.text"))
        service.destroy()
        assertNull(HomewardVpnService.running.value)
    }

    @Test
    fun `receivers do no harm on a phone that is in no family`() {
        for (action in listOf(null, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, "something.else")) {
            PolicyReceiver().onReceive(context, Intent(action))
        }
        assertNull(shadowOf(context as Application).nextStartedService)
    }

    private fun install(name: String, launchable: Boolean = false, system: Boolean = false) {
        val app = ApplicationInfo().apply {
            packageName = name
            enabled = true
            flags = ApplicationInfo.FLAG_INSTALLED or if (system) ApplicationInfo.FLAG_SYSTEM else 0
        }
        val packages = shadowOf(context.packageManager)
        packages.installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = app
        })
        if (!launchable) return
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        packages.addResolveInfoForIntent(main, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = name
                this.name = "$name.Main"
                applicationInfo = app
            }
        })
    }
}
