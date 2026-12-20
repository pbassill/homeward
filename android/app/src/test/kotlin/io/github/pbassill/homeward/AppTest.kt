package io.github.pbassill.homeward

import android.Manifest
import android.app.Application
import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.guard.AdminReceiver
import io.github.pbassill.homeward.link.LinkService
import io.github.pbassill.homeward.link.StartReceiver
import io.github.pbassill.homeward.link.WatchdogReceiver
import io.github.pbassill.homeward.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real application class and manifest on Robolectric, which has no Keystore, network or Device Owner. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val packages = context.packageManager

    @Test
    fun `a new phone offers to join or start a family`() {
        compose.onNodeWithText(context.getString(R.string.setup_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.setup_create)).performClick()
        compose.onNodeWithText(context.getString(R.string.create_title)).assertIsDisplayed()
        assertNull(context.graph.family.info.value)
        assertEquals(LinkState.NotPaired, context.graph.link.state.value)
        assertFalse(context.graph.ownership.isDeviceOwner())
    }

    @Test
    fun `receivers do nothing harmful on a phone that is not paired`() {
        for (action in listOf(Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            StartReceiver().onReceive(context, Intent(action))
        }
        WatchdogReceiver().onReceive(context, Intent())
        assertNull(shadowOf(context as Application).nextStartedService)
    }

    @Test
    fun `the link service goes to the foreground at once`() {
        val service = Robolectric.buildService(LinkService::class.java).create().get()
        val notice = shadowOf(service).lastForegroundNotification
        assertEquals(context.getString(R.string.link_not_paired), notice.extras.getString("android.text"))
    }

    @Test
    fun `the admin receiver can be made Device Owner and nothing else is exported`() {
        val admin = packages.getReceiverInfo(
            ComponentName("io.github.pbassill.homeward", "io.github.pbassill.homeward.guard.AdminReceiver"),
            PackageManager.ComponentInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
        )
        assertEquals(Manifest.permission.BIND_DEVICE_ADMIN, admin.permission)
        assertTrue(admin.directBootAware)
        assertTrue(admin.metaData.containsKey(DeviceAdminReceiver.DEVICE_ADMIN_META_DATA))
        assertTrue(DeviceAdminReceiver::class.java.isAssignableFrom(AdminReceiver::class.java))

        val link = packages.getServiceInfo(ComponentName(context, LinkService::class.java), PackageManager.ComponentInfoFlags.of(0))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, link.foregroundServiceType)
        assertTrue(link.directBootAware)
        assertFalse(link.exported)
        for (receiver in listOf(StartReceiver::class.java, WatchdogReceiver::class.java)) {
            val info = packages.getReceiverInfo(ComponentName(context, receiver), PackageManager.ComponentInfoFlags.of(0))
            assertFalse(info.exported)
            assertTrue(info.directBootAware)
        }
    }
}
