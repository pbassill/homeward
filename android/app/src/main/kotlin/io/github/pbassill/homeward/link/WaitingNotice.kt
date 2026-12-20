package io.github.pbassill.homeward.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Notices

/**
 * After a reboot this phone can receive messages but not read them until it is unlocked. This one is for those that
 * cannot be an SOS, and for a child's phone, so it makes no sound. `AlertCentre` sounds the siren for the others.
 */
class WaitingNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun show(waiting: Boolean) {
        if (!waiting) return manager.cancel(Notices.WAITING_FOR_UNLOCK)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.channel_waiting), NotificationManager.IMPORTANCE_LOW),
        )
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(context.getString(R.string.waiting_title))
            .setContentText(context.getString(R.string.waiting_text))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
        manager.notify(Notices.WAITING_FOR_UNLOCK, notice)
    }

    private companion object {
        const val CHANNEL = "link-waiting"
    }
}
