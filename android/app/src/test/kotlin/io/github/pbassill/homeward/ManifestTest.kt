package io.github.pbassill.homeward

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The manifest that every team and library adds to, as it comes out of the build. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ManifestTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun manifest(flags: Int) =
        context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))

    private val permissions get() = manifest(PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSortedSet()

    private fun shortName(name: String) = name.removePrefix(context.packageName + ".")

    @Test
    fun `every permission has its reason written down, and no reason is left over`() {
        val row = Regex("""^\| `([A-Za-z_.]+)` \|.*\| \S.* \|$""")
        val explained = File(checkNotNull(System.getProperty("homeward.permissions"))).readLines()
            .mapNotNull { row.find(it)?.groupValues?.get(1) }
        assertEquals(explained.toSortedSet(), permissions)
        assertEquals("each is listed once", explained.toSet().size, explained.size)
    }

    @Test
    fun `each foreground service has the permission for each of its types, and no type goes unused`() {
        val needs = mapOf(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE to Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED to Manifest.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA to Manifest.permission.FOREGROUND_SERVICE_CAMERA,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE to Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION to Manifest.permission.FOREGROUND_SERVICE_LOCATION,
        )
        val used = manifest(PackageManager.GET_SERVICES).services.orEmpty().fold(0) { all, it -> all or it.foregroundServiceType }
        assertEquals("a new type needs a line above", needs.keys.reduce(Int::or), used)
        assertEquals(needs.values.toSortedSet(), permissions.filter { "FOREGROUND_SERVICE_" in it }.toSortedSet())
    }

    /** Safety rule 1: no other app can reach the SOS. */
    @Test
    fun `other apps can reach only the front door, and Android the parts it must start`() {
        val all = manifest(
            PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or PackageManager.GET_ACTIVITIES,
        )
        val ours = listOf(all.activities, all.services, all.receivers, all.providers).flatMap { it.orEmpty().toList() }
            .filter { it.name.startsWith(context.packageName) }
        assertEquals(
            mapOf(
                "ui.MainActivity" to null,
                "guard.AdminReceiver" to Manifest.permission.BIND_DEVICE_ADMIN,
                "guard.vpn.HomewardVpnService" to Manifest.permission.BIND_VPN_SERVICE,
                "sos.SosTile" to Manifest.permission.BIND_QUICK_SETTINGS_TILE,
            ),
            ours.filter { it.exported }.associate {
                shortName(it.name) to ((it as? ServiceInfo)?.permission ?: (it as? ActivityInfo)?.permission)
            },
        )
        val shut = ours.filterNot { it.exported }.map { shortName(it.name) }
        assertEquals(emptySet<String>(), setOf("sos.SosActivity", "sos.SosService", "alert.AlertActivity", "alert.UnlockActivity") - shut.toSet())
    }
}
