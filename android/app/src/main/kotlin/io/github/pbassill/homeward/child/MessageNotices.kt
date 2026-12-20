package io.github.pbassill.homeward.child

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.contract.byItself
import io.github.pbassill.homeward.contract.relayNow
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.MainActivity
import kotlinx.coroutines.launch

/** Which messages the child has still to see, newest first. */
fun unseen(messages: List<Message>): List<Message> = messages.filter { it.receivedAt != null && !it.seenHere }

/**
 * Tells the child about messages. During an SOS it shows nothing, because a phone that lights up or makes a
 * sound could give the child away. What came meanwhile is shown, without a sound, once the SOS is over.
 */
class MessageNotices(private val context: Context, private val graph: Graph) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun start() {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.child_channel_messages), NotificationManager.IMPORTANCE_HIGH)
        manager.createNotificationChannel(channel)
        graph.scope.launch { graph.messages.messages.collect { clearSeen(it) } }
        graph.scope.launch {
            var during = false
            graph.sosState.active.collect { sos ->
                if (sos == null && during && isChild()) showMissed()
                during = sos != null
            }
        }
    }

    fun onBroadcast(incoming: Incoming) {
        val message = incoming.payload as? Payload.Broadcast ?: return
        if (graph.sosState.active.value != null) return
        // A message that comes a second time. The history, which is told first, still has it from before.
        if (graph.messages.messages.value.any { it.id == incoming.id && it.seenHere }) return
        // A parent's phone that was offline sends late, and a relay could hold a message back. "Come now" from last
        // night must not ring. Both times count, and neither is judged by this phone's own clock.
        val said = minOf(incoming.receivedAt, incoming.sentAt)
        val loud = graph.relayNow() - said < OLD_MILLIS
        show(incoming.id, message.text, message.urgent, incoming.sentAt, loud)
    }

    private fun showMissed() = unseen(graph.messages.messages.value).forEach { show(it.id, it.text, it.urgent, it.sentAt, loud = false) }

    private fun show(id: String, text: String, urgent: Boolean, sentAt: Long, loud: Boolean) {
        val open = PendingIntent.getActivity(context, 0, MainActivity.intent(context, ChildFeature.HOME), PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setWhen(sentAt)
            .setShowWhen(true)
            .setContentTitle(context.getString(if (urgent) R.string.child_message_urgent else R.string.child_message_new))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        // The platform builder has no setSilent. Only the summary of this group may sound, and it has none.
        if (loud) notice.byItself(id) else notice.setGroup("quiet").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        manager.notify(id, NOTICE, notice.build())
    }

    private fun clearSeen(messages: List<Message>) {
        val seen = messages.filter { it.seenHere }.mapTo(HashSet()) { it.id }
        manager.activeNotifications.filter { it.id == NOTICE && it.tag in seen }.forEach { manager.cancel(it.tag, it.id) }
    }

    private fun isChild() = graph.family.info.value?.self?.role == Role.CHILD

    private companion object {
        const val CHANNEL = "child-messages"
        const val OLD_MILLIS = 10 * 60_000L
        val NOTICE = Notices.CHILD.first
    }
}
