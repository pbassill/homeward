package io.github.pbassill.homeward.parent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.MainActivity

/** Tells a parent about messages from the other parent, and when a child presses "I'm OK". */
class MessageNotices(private val app: Context, private val family: Family, private val clock: Clock) {
    private val manager = app.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(MESSAGES, app.getString(R.string.parent_channel_messages), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(URGENT, app.getString(R.string.parent_channel_urgent), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CHECK_INS, app.getString(R.string.parent_channel_checkins), NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    fun onMessage(incoming: Incoming) {
        if (!isParent()) return
        val message = incoming.payload as Payload.Broadcast
        val from = incoming.from.name ?: app.getString(R.string.alert_other_parent)
        val title = app.getString(if (message.urgent) R.string.parent_notice_urgent else R.string.parent_notice_message, from)
        post(incoming, if (message.urgent) URGENT else MESSAGES, title, message.text, Routes.MESSAGES, MESSAGE_ID)
    }

    fun onCheckIn(incoming: Incoming) {
        if (!isParent()) return
        val child = incoming.from.name ?: app.getString(R.string.alert_unknown_child)
        val at = Times.at(incoming.receivedAt, clock.now())
        val title = app.getString(R.string.parent_notice_checkin, child)
        post(incoming, CHECK_INS, title, app.getString(R.string.parent_notice_checkin_text, at), Routes.HOME, CHECK_IN_ID)
    }

    private fun post(incoming: Incoming, channel: String, title: String, text: String, route: String, id: Int) {
        val builder = Notification.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setWhen(incoming.receivedAt)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(
                PendingIntent.getActivity(app, route.hashCode(), MainActivity.intent(app, route), PendingIntent.FLAG_IMMUTABLE),
            )
        // A phone that was off, or has only just joined, receives old messages. Show them without a sound.
        if (clock.now() - incoming.receivedAt > FRESH_MILLIS) {
            builder.setGroup("parent-old").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        }
        manager.notify(incoming.id, id, builder.build())
    }

    private fun isParent() = family.info.value?.self?.role == Role.PARENT

    private companion object {
        const val MESSAGES = "parent-messages"
        const val URGENT = "parent-urgent"
        const val CHECK_INS = "parent-checkins"
        const val FRESH_MILLIS = 15 * 60_000L
        val MESSAGE_ID = Notices.PARENT.first + 10
        val CHECK_IN_ID = Notices.PARENT.first + 11
    }
}
