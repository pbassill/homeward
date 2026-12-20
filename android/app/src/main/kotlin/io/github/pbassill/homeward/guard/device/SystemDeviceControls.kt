package io.github.pbassill.homeward.guard.device

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Bundle
import android.os.PowerManager
import android.os.UserManager
import androidx.core.net.toUri
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.DeviceOwnership
import io.github.pbassill.homeward.guard.AdminReceiver
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.link.LinkService

/**
 * [DeviceControls] on a real phone. Each function reads back what Android says afterwards, and answers with
 * that. Anything Android refuses, by an exception or in silence, is therefore "false" and never a crash.
 */
class SystemDeviceControls(private val context: Context, private val ownership: DeviceOwnership) : DeviceControls {
    private val policy = context.getSystemService(DevicePolicyManager::class.java)
    private val users = context.getSystemService(UserManager::class.java)
    private val packages = context.packageManager
    private val admin = ComponentName(context, AdminReceiver::class.java)
    private val self = context.packageName

    override fun isDeviceOwner() = ownership.isDeviceOwner()

    override fun canGrantSensors() = check("sensor grants") { policy.canAdminGrantSensorsPermissions() }

    override fun grant(permission: String) = ensure(
        "a permission",
        isRight = {
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED &&
                policy.getPermissionGrantState(admin, self, permission) == DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
        },
        change = { policy.setPermissionGrantState(admin, self, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) },
    )

    override fun ungrant(permission: String) = ensure(
        "letting go of a permission",
        isRight = { policy.getPermissionGrantState(admin, self, permission) == DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT },
        change = { policy.setPermissionGrantState(admin, self, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT) },
    )

    override fun turnLocationOn() = ensure(
        "location",
        isRight = { context.getSystemService(LocationManager::class.java).isLocationEnabled },
        change = { policy.setLocationEnabled(admin, true) },
    )

    override fun turnAutomaticTimeOn() = ensure(
        "automatic time",
        isRight = { policy.getAutoTimeEnabled(admin) },
        change = { policy.setAutoTimeEnabled(admin, true) },
    )

    override fun blockUninstall(blocked: Boolean) = ensure(
        "the uninstall block",
        isRight = { policy.isUninstallBlocked(admin, self) == blocked },
        change = { policy.setUninstallBlocked(admin, self, blocked) },
    )

    override fun blockForceStop(blocked: Boolean) = ensure(
        "the force stop block",
        isRight = { (self in policy.getUserControlDisabledPackages(admin)) == blocked },
        change = { policy.setUserControlDisabledPackages(admin, if (blocked) listOf(self) else emptyList()) },
    )

    override fun hasRestriction(restriction: String) = check("a restriction") { users.hasUserRestriction(restriction) }

    override fun setRestriction(restriction: String, on: Boolean) = ensure(
        "a restriction",
        isRight = { users.hasUserRestriction(restriction) == on },
        change = { if (on) policy.addUserRestriction(admin, restriction) else policy.clearUserRestriction(admin, restriction) },
    )

    /** There is no call for "off", only this setting. If it is refused, "automatic" at least lets our filter answer. */
    override fun turnPrivateDnsOff(): Boolean {
        val off = ensure(
            "private DNS",
            isRight = { policy.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_OFF },
            change = { policy.setGlobalSetting(admin, PRIVATE_DNS_MODE, PRIVATE_DNS_OFF) },
        )
        if (!off) resetPrivateDns()
        return off
    }

    override fun resetPrivateDns() = ensure(
        "automatic private DNS",
        isRight = { policy.getGlobalPrivateDnsMode(admin) == DevicePolicyManager.PRIVATE_DNS_MODE_OPPORTUNISTIC },
        change = { policy.setGlobalPrivateDnsModeOpportunistic(admin) },
    )

    override fun isInstalled(packageName: String): Boolean = try {
        packages.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0)).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    override fun installedApps(): Set<String> = addedAppsFor(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))

    override fun browsers(): Set<String> = addedAppsFor(
        Intent(Intent.ACTION_VIEW, "https://example.com/".toUri()).addCategory(Intent.CATEGORY_BROWSABLE),
    ) - BrowserPolicy.VANADIUM

    private fun addedAppsFor(intent: Intent): Set<String> {
        // Both direct boot flags, because before the first unlock Android leaves most apps out.
        val flags = PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE or PackageManager.MATCH_ALL
        return packages.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
            .map { it.activityInfo.applicationInfo }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != self }
            .mapTo(sortedSetOf()) { it.packageName }
    }

    override fun setSuspended(packageName: String, on: Boolean) = ensure(
        "switching an app off or on",
        isRight = { policy.isPackageSuspended(admin, packageName) == on },
        change = { policy.setPackagesSuspended(admin, arrayOf(packageName), on) },
    )

    override fun versionOf(packageName: String): String? = try {
        packages.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName.orEmpty()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    override fun setLockScreenNotice(on: Boolean): Boolean {
        val text = if (on) context.getString(R.string.managed_banner) else null
        return ensure(
            "the line on the lock screen",
            isRight = { policy.deviceOwnerLockScreenInfo?.toString() == text },
            change = { policy.setDeviceOwnerLockScreenInfo(admin, text) },
        )
    }

    override fun isManagedNoticeVisible() = check("our own notification") {
        val notifications = context.getSystemService(NotificationManager::class.java)
        // No channel yet means that the service has not started, which is for others to report.
        val hidden = notifications.getNotificationChannel(LinkService.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        notifications.areNotificationsEnabled() && !hidden
    }

    override fun setAppSettings(packageName: String, settings: Map<String, Any>) = ensure(
        "managed settings",
        isRight = { valuesIn(policy.getApplicationRestrictions(admin, packageName)) == settings },
        change = { policy.setApplicationRestrictions(admin, packageName, bundleOf(settings)) },
    )

    override fun isExemptFromBatterySaving() =
        check("battery saving") { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(self) }

    @Suppress("DEPRECATION") // Nothing replaces it for a phone that is to go on being used.
    override fun clearDeviceOwner() = ensure(
        "giving up device owner",
        isRight = { !ownership.isDeviceOwner() },
        change = { policy.clearDeviceOwnerApp(self) },
    )

    /** Leaves alone what is already right, and otherwise changes it and looks again. */
    private fun ensure(what: String, isRight: () -> Boolean, change: () -> Unit): Boolean {
        if (check(what, isRight)) return true
        check(what) {
            change()
            true
        }
        return check(what, isRight).also { if (!it) Logs.warn("not applied: $what") }
    }

    /** The system throws many kinds of error here, and some only on some phones. None may stop the next step. */
    private fun check(what: String, question: () -> Boolean): Boolean = try {
        question()
    } catch (e: RuntimeException) {
        Logs.warn("refused: $what", e)
        false
    }

    private companion object {
        const val PRIVATE_DNS_MODE = "private_dns_mode"
        const val PRIVATE_DNS_OFF = "off"

        fun bundleOf(settings: Map<String, Any>) = Bundle().apply {
            for ((key, value) in settings) {
                when (value) {
                    is String -> putString(key, value)
                    is Boolean -> putBoolean(key, value)
                    is Int -> putInt(key, value)
                    is List<*> -> putStringArray(key, value.map { it as String }.toTypedArray())
                    else -> throw IllegalArgumentException("a managed setting has an unknown type")
                }
            }
        }

        @Suppress("DEPRECATION") // The typed getters need to be told the type, which is the question here.
        fun valuesIn(bundle: Bundle?): Map<String, Any?> = bundle?.keySet().orEmpty().associateWith { key ->
            when (val value = bundle?.get(key)) {
                is Array<*> -> value.toList()
                else -> value
            }
        }
    }
}
