package io.github.pbassill.homeward.sos

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.ui.MainActivity
import kotlinx.coroutines.launch

/**
 * Lets an SOS use the camera, the microphone and location with the display off. The SOS itself is in
 * [SosEngine]. It is not exported, and it refuses to run unless the child held the button in [SosActivity]
 * or an SOS is already active. No message can start it.
 */
class SosService : LifecycleService() {
    private val engine by lazy { Sos.of(this).engine }

    /** Whether the engine knows about the SOS this was started for. */
    private var told = false

    override fun onCreate() {
        super.onCreate()
        lifecycleScope.launch { engine.needsService.collect { needed -> if (!needed && told) stop() } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val held = intent?.getStringExtra(HELD)
        if (held == null && graph.sosState.active.value == null) {
            Logs.warn("refused to start the SOS service: nobody asked for help")
            // Android demands the foreground of a service that was started this way, even to stop it.
            goForeground()
            stop()
            return START_NOT_STICKY
        }
        engine.onForeground(goForeground())
        if (held != null) engine.begin(drill = held == DRILL) else engine.resume()
        told = true
        return START_STICKY
    }

    override fun onDestroy() {
        // If the SOS is still going on, the engine will start this again.
        engine.onForeground(0)
        super.onDestroy()
    }

    private fun stop() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Asks for less and less. Returns what Android allowed, or 0: the SOS goes on in any case. */
    private fun goForeground(): Int {
        val notice = notice()
        for (types in listOf(ALL_TYPES, ALL_TYPES and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)) {
            try {
                startForeground(Notices.LINK, notice, types)
                return types
            } catch (e: RuntimeException) {
                Logs.warn("Android refused foreground types $types", e)
            }
        }
        return 0
    }

    /**
     * The notification must not show that there is an SOS, so this shares the one that is always there,
     * word for word. Android lets two services of one app share an id, and keeps it until both have gone.
     */
    private fun notice(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        return alwaysThere(manager) ?: plainNotice(manager)
    }

    private fun alwaysThere(manager: NotificationManager): Notification? = try {
        manager.activeNotifications.firstOrNull { it.id == Notices.LINK }?.notification
    } catch (e: RuntimeException) {
        Logs.warn("could not read our own notification", e)
        null
    }

    private fun plainNotice(manager: NotificationManager): Notification {
        val channel = NotificationChannel(CHANNEL, getString(R.string.channel_link), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(getString(R.string.notice_child_title))
            .setContentText(getString(R.string.channel_link))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    companion object {
        const val ALL_TYPES = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        private const val CHANNEL = "child-running"
        private const val HELD = "held"
        private const val DRILL = "drill"
        private const val REAL = "real"

        /**
         * The child has held the button. It takes the activity itself, so that nothing else can call it.
         * Throws if Android refuses.
         */
        internal fun start(from: SosActivity, drill: Boolean) {
            ContextCompat.startForegroundService(
                from,
                Intent(from, SosService::class.java).putExtra(HELD, if (drill) DRILL else REAL),
            )
        }
    }
}
