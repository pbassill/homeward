package io.github.pbassill.homeward.contract.fakes

import android.app.Notification

/**
 * Whether Android lets this notification sound, and open a screen, while others of ours are showing. Robolectric does
 * not bundle notifications, so this is the rule of Android 16 in words: one with no group is bundled and silenced.
 */
fun staysLoud(notice: Notification): Boolean = notice.group != null && notice.groupAlertBehavior == Notification.GROUP_ALERT_ALL
