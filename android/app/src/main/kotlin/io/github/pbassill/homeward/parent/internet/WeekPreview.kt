package io.github.pbassill.homeward.parent.internet

import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.PolicyClock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** One stretch of a day with the internet off. [to] is null when it lasts until midnight. */
data class OffTime(val from: LocalTime, val to: LocalTime?, val start: Float, val end: Float)

data class DayPreview(val date: LocalDate, val off: List<OffTime>) {
    val isOffAllDay: Boolean get() = off.singleOrNull()?.let { it.from == LocalTime.MIDNIGHT && it.to == null } == true
}

/** Works out when the internet will be off, with the same clock that the child's phone uses. */
object WeekPreview {
    private const val DAYS = 7L

    /** Seven days beginning with today, in the policy's own time zone. [policy] must be valid. */
    fun of(policy: Policy, now: Long): List<DayPreview> {
        val zone = ZoneId.of(policy.tz)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        // A pause made this afternoon does not change what this morning was like.
        val before = offBetween(PolicyClock(policy.copy(blockUntil = null, allowUntil = null)), startOf(today, zone), now)
        val off = joined(before + offBetween(PolicyClock(policy), now, startOf(today.plusDays(DAYS), zone)))
        return (0 until DAYS).map { day(today.plusDays(it), zone, off) }
    }

    private fun offBetween(clock: PolicyClock, from: Long, to: Long): List<LongRange> = buildList {
        var at = from
        while (at < to) {
            val state = clock.stateAt(at)
            val until = minOf(state.nextChange ?: to, to)
            if (!state.internetOn) add(at until until)
            at = until
        }
    }

    private fun joined(ranges: List<LongRange>): List<LongRange> = ranges.fold(emptyList()) { all, next ->
        val last = all.lastOrNull()
        if (last != null && last.last + 1 == next.first) all.dropLast(1) + listOf(last.first..next.last) else all + listOf(next)
    }

    private fun day(date: LocalDate, zone: ZoneId, off: List<LongRange>): DayPreview {
        val start = startOf(date, zone)
        val end = startOf(date.plusDays(1), zone)
        fun share(at: Long) = (at - start).toFloat() / (end - start)
        fun time(at: Long) = Instant.ofEpochMilli(at).atZone(zone).toLocalTime()
        val parts = off.mapNotNull { range ->
            val from = maxOf(range.first, start)
            val to = minOf(range.last + 1, end)
            if (from >= to) null else OffTime(time(from), if (to == end) null else time(to), share(from), share(to))
        }
        return DayPreview(date, parts)
    }

    private fun startOf(date: LocalDate, zone: ZoneId): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()
}
