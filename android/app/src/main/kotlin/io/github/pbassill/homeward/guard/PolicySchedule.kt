package io.github.pbassill.homeward.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.graph
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class SystemPolicyAlarm(private val context: Context) : PolicyAlarm {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    override fun set(at: Long): Boolean = try {
        val exact = alarms.canScheduleExactAlarms()
        if (exact) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm())
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm())
        }
        exact
    } catch (e: RuntimeException) {
        Logs.warn("could not set the policy alarm", e)
        false
    }

    override fun cancel() = alarms.cancel(alarm())

    private fun alarm(): PendingIntent =
        PendingIntent.getBroadcast(context, 0, Intent(context, PolicyReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
}

/** The alarm for the next change, and changes of the clock or time zone. All mean the same: look at the rules again. */
class PolicyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            null, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> look(context)
        }
    }

    private fun look(context: Context) {
        val graph = context.graph
        val awake = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeward:policy")
        awake.acquire(WAKE_MILLIS)
        // Null when a test calls the receiver itself.
        val broadcast: PendingResult? = goAsync()
        graph.scope.launch {
            try {
                val work = GuardFeature.look(graph)
                withTimeoutOrNull(BROADCAST_MILLIS) { work.join() }
                broadcast?.finish()
                work.join()
            } finally {
                if (awake.isHeld) awake.release()
            }
        }
    }

    private companion object {
        /** A broadcast must be finished within ten seconds. The work goes on after that, under the wake lock. */
        const val BROADCAST_MILLIS = 8_000L
        const val WAKE_MILLIS = 60_000L
    }
}
