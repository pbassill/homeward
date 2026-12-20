package io.github.pbassill.homeward.alert

import android.app.NotificationManager

/**
 * What Do Not Disturb does to the siren. Android mutes alarms without telling the app that plays one: the player
 * goes on "playing" without a sound. Throws what Android throws.
 */
class DoNotDisturb(private val manager: NotificationManager) {
    /** It is on in some form. It may let alarms through, but another app's mode can have rules that nobody can read. */
    fun isOn(): Boolean = manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL

    /** Nothing at all gets through. */
    fun isTotalSilence(): Boolean = manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE

    /** Alarms are muted at this moment. */
    fun mutesAlarmsNow(): Boolean = when (manager.currentInterruptionFilter) {
        NotificationManager.INTERRUPTION_FILTER_ALL, NotificationManager.INTERRUPTION_FILTER_ALARMS -> false
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> !allowsAlarms(manager.consolidatedNotificationPolicy)
        else -> true
    }

    /** Alarms are muted now, or would be as soon as somebody turned it on. Needs access to Do Not Disturb. */
    fun wouldMuteAlarms(): Boolean = mutesAlarmsNow() || !allowsAlarms(manager.notificationPolicy)

    private fun allowsAlarms(policy: NotificationManager.Policy) =
        policy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS != 0
}
