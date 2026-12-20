package io.github.pbassill.homeward.parent

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalResources
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.ui.LocalGraph
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How this app writes times and ages. */
object Times {
    private val time = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)
    private val exact = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.UK)
    private val dayAndTime = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.UK)
    private val dayAndExactly = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm:ss", Locale.UK)

    /** "20:00" today, otherwise "Mon 5 Jan, 20:00". */
    fun at(millis: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val then = Instant.ofEpochMilli(millis).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return (if (then.toLocalDate() == today) time else dayAndTime).format(then)
    }

    /** "20:00". Where the rules count in another time zone than this phone, "21:00 in Paris, 20:00 here". */
    fun inZone(resources: Resources, millis: Long, now: Long, zone: ZoneId, here: ZoneId = ZoneId.systemDefault()): String {
        val then = Instant.ofEpochMilli(millis)
        if (zone.rules.getOffset(then) == here.rules.getOffset(then)) return at(millis, now, here)
        val place = zone.id.substringAfterLast('/').replace('_', ' ')
        return resources.getString(R.string.parent_time_both, at(millis, now, zone), place, at(millis, now, here))
    }

    /** "20:00:05" today, otherwise with the day as well: a time alone would look like today's. */
    fun exactly(millis: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val then = Instant.ofEpochMilli(millis).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return (if (then.toLocalDate() == today) exact else dayAndExactly).format(then)
    }

    /** "40 seconds ago". A time in the future can only come from a clock that is wrong, so it is not hidden. */
    fun ago(resources: Resources, millis: Long, now: Long): String {
        val seconds = (now - millis) / 1000
        return when {
            seconds < -120 -> resources.getString(R.string.parent_clock_ahead)
            seconds < 5 -> resources.getString(R.string.parent_just_now)
            seconds < 60 -> plural(resources, R.plurals.parent_seconds_ago, seconds)
            seconds < 60 * 60 -> plural(resources, R.plurals.parent_minutes_ago, seconds / 60)
            seconds < 24 * 60 * 60 -> plural(resources, R.plurals.parent_hours_ago, seconds / 3600)
            else -> plural(resources, R.plurals.parent_days_ago, seconds / 86_400)
        }
    }

    private fun plural(resources: Resources, id: Int, count: Long) = resources.getQuantityString(id, count.toInt(), count.toInt())
}

/** The time now, kept fresh while on screen. */
@Composable
fun rememberNow(everyMillis: Long = 1_000): State<Long> {
    val clock = LocalGraph.current.clock
    return produceState(clock.now(), clock, everyMillis) {
        while (true) {
            value = clock.now()
            delay(everyMillis)
        }
    }
}

@Composable
fun agoText(millis: Long, now: Long): String = Times.ago(LocalResources.current, millis, now)

/** A time from a child's rules, in their own [zone], and here as well if that is another time. */
@Composable
fun timeIn(zone: ZoneId, millis: Long, now: Long): String = Times.inZone(LocalResources.current, millis, now, zone)
