package io.github.pbassill.homeward.alert

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.PowerManager
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.contract.joinedAfter
import io.github.pbassill.homeward.core.geo.OsGrid
import io.github.pbassill.homeward.parent.Routes
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.parent.place.Geo
import io.github.pbassill.homeward.parent.place.Point
import io.github.pbassill.homeward.ui.MainActivity
import kotlin.math.ceil

/** The notification for an SOS, the screen it opens, and the wake lock while it sounds. */
class AlertNotices(private val app: Context, private val family: Family, private val clock: Clock) : AlertOutput {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeward:alert").apply { setReferenceCounted(false) }
    private val shown = HashMap<String, String>()
    private val insisting = HashSet<String>()
    private val askedForScreen = HashMap<String, Long>()
    private val quiet = DoNotDisturb(manager)

    init {
        try {
            makeChannels()
        } catch (e: RuntimeException) {
            // The siren does not need a channel, so it must not be lost with this.
            Logs.warn("the alert channels could not be made", e)
        }
    }

    /**
     * Safe to repeat. Android lets the channel through Do Not Disturb only if access was granted before this call
     * and nobody has edited the channel, so it is called again whenever that may have changed.
     */
    fun makeChannels() {
        val sos = NotificationChannel(CHANNEL, app.getString(R.string.alert_channel), NotificationManager.IMPORTANCE_HIGH).apply {
            description = app.getString(R.string.alert_channel_text)
            setBypassDnd(true)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(
                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
            )
        }
        val over = NotificationChannel(CHANNEL_OVER, app.getString(R.string.alert_channel_over), NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannels(listOf(sos, over))
    }

    override fun sirenMayBeMuted(): Boolean = quiet.isOn()

    override fun sirenIsMuted(): Boolean = quiet.mutesAlarmsNow()

    override fun show(alert: Alert, acknowledged: Boolean, insistent: Boolean) {
        val name = nameOf(alert)
        val title = app.getString(if (alert.drill) R.string.alert_notice_drill else R.string.alert_notice_sos, name)
        val text = when {
            !acknowledged -> app.getString(R.string.alert_notice_unseen)
            family.info.value.joinedAfter(alert) -> app.getString(R.string.alert_from_before)
            alert.safeAt != null -> app.getString(R.string.alert_notice_safe, name)
            else -> app.getString(R.string.alert_notice_seen)
        }
        // The place is added once nobody needs waking, so that it can be read out during a call.
        val place = if (acknowledged) placeText(alert) else null
        val content = "$title|$text|$place|$insistent"
        val anew = !acknowledged && screenWasMissed(alert.key)
        if (!anew && shown[alert.key] == content && isShowing(alert.key)) return

        val public = builder(title, text, alert, acknowledged).build()
        val builder = builder(title, listOfNotNull(text, place).joinToString("\n"), alert, acknowledged)
            .setPublicVersion(public)
            .setVisibility(if (acknowledged) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_PUBLIC)
        if (!acknowledged) builder.setFullScreenIntent(open(alert, dial = false), true)
        val insists = insistent && !acknowledged
        // Do Not Disturb may come on while the siren runs, and then this notice has to begin to sound.
        if (insists && alert.key !in insisting) builder.setOnlyAlertOnce(false)
        if (insists) insisting += alert.key else insisting -= alert.key
        val notice = builder.build()
        if (insists) notice.flags = notice.flags or Notification.FLAG_INSISTENT
        if (anew) manager.cancel(alert.key, ONGOING)
        manager.notify(alert.key, ONGOING, notice)
        shown[alert.key] = content
    }

    /**
     * Android opens the screen of a notification once, when it first appears, and not at all if its own interface is
     * just then starting again. So while nobody has answered and the display is dark, the notification is taken away
     * and shown anew. Says whether it is time for that, and remembers when it was.
     */
    private fun screenWasMissed(key: String): Boolean {
        val now = clock.elapsed()
        val asked = askedForScreen[key]
        if (asked != null && isShowing(key) && (power.isInteractive || now - asked < SCREEN_AGAIN_MILLIS)) return false
        askedForScreen[key] = now
        return asked != null
    }

    private var sealedShown: Boolean? = null

    override fun showSealed(insistent: Boolean) {
        val anew = screenWasMissed(SEALED)
        if (!anew && sealedShown == insistent && isShowing(SEALED)) return
        val text = app.getString(R.string.alert_sealed_text)
        val open = PendingIntent.getActivity(
            app, SEALED.hashCode(), UnlockActivity.intent(app), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notice = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(app.getString(R.string.alert_sealed_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setOngoing(true)
            // Do Not Disturb may come on while the siren runs, and then this notice has to begin to sound.
            .setOnlyAlertOnce(!insistent)
            .setColor(SOS_COLOUR)
            .build()
        if (insistent) notice.flags = notice.flags or Notification.FLAG_INSISTENT
        if (anew) manager.cancel(SEALED, ONGOING)
        manager.notify(SEALED, ONGOING, notice)
        sealedShown = insistent
    }

    override fun hideSealed() {
        if (sealedShown == null) return
        manager.cancel(SEALED, ONGOING)
        sealedShown = null
        askedForScreen -= SEALED
    }

    private fun builder(title: String, text: String, alert: Alert, acknowledged: Boolean): Notification.Builder {
        val builder = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_ALARM)
            .setContentIntent(open(alert, dial = false))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setWhen(alert.startedAt ?: alert.receivedAt)
            .setShowWhen(true)
            .setColor(if (alert.drill) DRILL_COLOUR else SOS_COLOUR)
        if (acknowledged) builder.setSilentUpdate()
        builder.addAction(Notification.Action.Builder(null, app.getString(R.string.alert_open), open(alert, dial = false)).build())
        if (!alert.drill) {
            builder.addAction(Notification.Action.Builder(null, app.getString(R.string.alert_dial), open(alert, dial = true)).build())
        }
        return builder
    }

    /** Once it has been seen, changes to the text must not light the screen up again. */
    private fun Notification.Builder.setSilentUpdate() = setGroup(SEEN_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)

    override fun isShowing(key: String): Boolean = manager.activeNotifications.any { it.id == ONGOING && it.tag == key }

    override fun ended(alert: Alert, byThisPhone: Boolean, quietly: Boolean) {
        manager.cancel(alert.key, ONGOING)
        shown -= alert.key
        insisting -= alert.key
        askedForScreen -= alert.key
        if (byThisPhone) return
        val by = if (alert.endedBy == alert.child) {
            app.getString(R.string.alert_over_itself)
        } else {
            app.getString(R.string.alert_over_by, alert.endedBy?.let { family.info.value?.peer(it)?.name } ?: app.getString(R.string.alert_other_parent))
        }
        val builder = Notification.Builder(app, CHANNEL_OVER)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(app.getString(if (alert.drill) R.string.alert_over_drill else R.string.alert_over_sos, nameOf(alert)))
            .setContentText(by)
            .setWhen(alert.endedAt ?: alert.receivedAt)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    app, alert.key.hashCode(), MainActivity.intent(app, Routes.ALERT, alert.key),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        if (quietly) builder.setGroup(SEEN_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        manager.notify(alert.key, OVER, builder.build())
    }

    /** Works while the app is on screen. From the background Android refuses without an error. */
    override fun openScreen() {
        app.startActivity(AlertActivity.intent(app))
    }

    override fun stayAwake() {
        lock.acquire(AlertCentre.CHECK_MILLIS * 6)
    }

    private fun open(alert: Alert, dial: Boolean): PendingIntent = PendingIntent.getActivity(
        app, (alert.key + dial).hashCode(), AlertActivity.intent(app, alert.key, dial),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * This is read out to the operator, so a place from before the SOS says so first. It gives a time and not an age,
     * because nobody looks at the clock again for a notification that is already showing.
     */
    private fun placeText(alert: Alert): String? {
        val now = clock.now()
        val where = Whereabouts.of(alert, state = null, relayNow = now) ?: return null
        val loc = where.sighting.loc
        val grid = OsGrid.fromWgs84(loc.lat, loc.lon)?.reference()
        val lines = listOfNotNull(
            app.getString(R.string.alert_notice_place_before).takeIf { where.freshness == Freshness.BEFORE },
            grid,
            Geo.coordinates(Point(loc.lat, loc.lon)),
            app.getString(R.string.alert_notice_place_time, Times.exactly(loc.at, now), ceil(loc.acc).toInt()),
        )
        return lines.joinToString("\n")
    }

    private fun nameOf(alert: Alert): String =
        family.info.value?.peer(alert.child)?.name ?: app.getString(R.string.alert_unknown_child)

    companion object {
        const val CHANNEL = "alert-sos"
        const val CHANNEL_OVER = "alert-over"
        val ONGOING = Notices.PARENT.first
        val OVER = ONGOING + 1
        private const val SEALED = "sealed"
        private const val SCREEN_AGAIN_MILLIS = 20_000L
        private const val SEEN_GROUP = "alert-seen"
        private const val SOS_COLOUR = 0xFFB3261E.toInt()
        private const val DRILL_COLOUR = 0xFF1F4E79.toInt()
    }
}
