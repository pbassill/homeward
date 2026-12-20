package io.github.pbassill.homeward.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.appGraph
import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.MainActivity
import io.github.pbassill.homeward.ui.textFor
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps this process in the foreground, with the notification that says Homeward is here. The work
 * itself is in [LinkEngine], which runs for as long as the process does, with or without this service.
 */
class LinkService : LifecycleService() {
    override fun onCreate() {
        super.onCreate()
        val graph = appGraph
        val channel = NotificationChannel(CHANNEL, getString(R.string.channel_link), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        show(graph.family.info.value, graph.link.state.value)
        lifecycleScope.launch {
            combine(graph.family.info, graph.link.state, ::Pair).collect { (family, state) ->
                if (family == null) stopSelf() else show(family, state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_STICKY
    }

    private fun show(family: FamilyInfo?, state: LinkState) {
        try {
            startForeground(Notices.LINK, notice(family, state), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: IllegalStateException) {
            // Not allowed right now. The watchdog asks again.
            Logs.warn("could not run in the foreground", e)
            stopSelf()
        } catch (e: SecurityException) {
            Logs.warn("could not run in the foreground", e)
            stopSelf()
        }
    }

    private fun notice(family: FamilyInfo?, state: LinkState): Notification {
        val child = family?.self?.role == Role.CHILD
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(getString(if (child) R.string.notice_child_title else R.string.notice_parent_title))
            .setContentText(getString(textFor(state)))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        appGraph.notificationActions().forEach(builder::addAction)
        return builder.build()
    }

    companion object {
        internal const val CHANNEL = "link"

        /** Android may refuse to start it from the background. The engine still runs, and the watchdog asks again. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, LinkService::class.java))
            } catch (e: IllegalStateException) {
                Logs.warn("could not start the link service", e)
            } catch (e: SecurityException) {
                Logs.warn("could not start the link service", e)
            }
        }
    }
}
