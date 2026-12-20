package io.github.pbassill.homeward.link

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.protocol.StatusProblem

/**
 * An alarm that goes off if nothing puts it off. Every line from the relay does. It works while the
 * phone sleeps, when ordinary timers stand still.
 */
class Watchdog(private val context: Context, private val clock: Clock, private val problems: Problems) {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    fun arm() {
        val at = clock.elapsed() + LinkEngine.SILENCE_MILLIS
        val exact = alarms.canScheduleExactAlarms()
        problems.set(StatusProblem.EXACT_ALARM_NOT_ALLOWED, !exact)
        try {
            if (exact) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm())
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, alarm())
            }
        } catch (e: SecurityException) {
            Logs.warn("could not set the watchdog", e)
            problems.set(StatusProblem.EXACT_ALARM_NOT_ALLOWED, true)
        }
    }

    fun cancel() = alarms.cancel(alarm())

    private fun alarm(): PendingIntent =
        PendingIntent.getBroadcast(context, 0, Intent(context, WatchdogReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
}
