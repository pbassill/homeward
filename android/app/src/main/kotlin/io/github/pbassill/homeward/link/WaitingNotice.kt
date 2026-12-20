package io.github.pbassill.homeward.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Notices

/**
 * After a reboot this phone can receive messages but not read them until it is unlocked. One of them
 * might be an SOS, so say so loudly.
 */
class WaitingNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun show(waiting: Int) {
        if (waiting == 0) return manager.cancel(Notices.WAITING_FOR_UNLOCK)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.channel_waiting), NotificationManager.IMPORTANCE_HIGH),
        )
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(context.getString(R.string.waiting_title))
            .setContentText(context.getString(R.string.waiting_text))
            .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.waiting_text)))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        manager.notify(Notices.WAITING_FOR_UNLOCK, notice)
    }

    private companion object {
        const val CHANNEL = "link-waiting"
    }
}
