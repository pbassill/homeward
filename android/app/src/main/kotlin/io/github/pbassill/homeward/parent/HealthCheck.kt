package io.github.pbassill.homeward.parent

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.alert.AlertNotices
import io.github.pbassill.homeward.alert.DoNotDisturb

enum class Health {
    GOOD,
    BAD,

    /** Android would not say. */
    NOT_CONFIRMED,
}

/** What an SOS needs of this parent's phone. */
enum class HealthItem {
    NOTIFICATIONS, SOS_CHANNEL, FULL_SCREEN, DO_NOT_DISTURB, ALARMS_IN_DND, TOTAL_SILENCE, BATTERY, BACKGROUND, EXACT_ALARMS
}

/** @property fix opens the setting, where there is one. */
data class Finding(val item: HealthItem, val health: Health, val fix: Intent? = null)

/** Looks at this phone's own settings. Nothing is remembered: each look asks Android again. */
class HealthCheck(private val app: Context, private val notices: AlertNotices) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val ours = Uri.fromParts("package", app.packageName, null)
    private val quiet = DoNotDisturb(manager)

    fun look(): List<Finding> {
        // Access to Do Not Disturb only counts for the channel once it is made again.
        check { notices.makeChannels().let { true } }
        val sos = manager.getNotificationChannel(AlertNotices.CHANNEL)
        val channel = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, AlertNotices.CHANNEL)
        val hasAccess = check { manager.isNotificationPolicyAccessGranted } == Health.GOOD
        return listOf(
            Finding(
                HealthItem.NOTIFICATIONS, check(::mayNotify),
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName),
            ),
            Finding(HealthItem.SOS_CHANNEL, check { sos.importance >= NotificationManager.IMPORTANCE_HIGH }, channel),
            Finding(
                HealthItem.FULL_SCREEN, check { manager.canUseFullScreenIntent() },
                Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, ours),
            ),
            Finding(
                HealthItem.DO_NOT_DISTURB, check { hasAccess && sos.canBypassDnd() },
                if (hasAccess) channel else Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            ),
            Finding(
                HealthItem.ALARMS_IN_DND, check { !quiet.wouldMuteAlarms() },
                if (hasAccess) Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS) else Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            ),
            Finding(
                HealthItem.TOTAL_SILENCE, check { !quiet.isTotalSilence() },
                Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS),
            ),
            Finding(
                HealthItem.BATTERY,
                check { app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName) },
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, ours),
            ),
            Finding(
                HealthItem.BACKGROUND,
                check { !app.getSystemService(ActivityManager::class.java).isBackgroundRestricted },
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, ours),
            ),
            Finding(HealthItem.EXACT_ALARMS, check { app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() }),
        )
    }

    private fun mayNotify(): Boolean = manager.areNotificationsEnabled() &&
        app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun check(look: () -> Boolean): Health = try {
        if (look()) Health.GOOD else Health.BAD
    } catch (e: RuntimeException) {
        Logs.warn("a health check failed", e)
        Health.NOT_CONFIRMED
    }
}
