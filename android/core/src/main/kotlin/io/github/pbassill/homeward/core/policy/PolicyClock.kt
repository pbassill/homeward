package io.github.pbassill.homeward.core.policy

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

enum class PolicyReason { BLOCK_UNTIL, ALLOW_UNTIL, SCHEDULE, NO_RULE }

/**
 * @property internetOn what the phone should be doing at the moment asked about.
 * @property schedule the schedule in force, when [reason] is [PolicyReason.SCHEDULE].
 * @property nextChange when [internetOn] next flips, or null if it never will under this policy.
 */
data class PolicyState(
    val internetOn: Boolean,
    val reason: PolicyReason,
    val schedule: Schedule?,
    val nextChange: Long?,
)

/** Works out when the internet is on. Times are wall-clock in the policy's zone. */
class PolicyClock(private val policy: Policy) {
    private val zone: ZoneId
    private val active: List<Schedule>

    init {
        val problems = policy.problems()
        require(problems.isEmpty()) { "policy is not valid: $problems" }
        zone = requireNotNull(policy.zoneOrNull())
        active = policy.schedules.filter { it.enabled && it.days.isNotEmpty() }
    }

    fun stateAt(now: Long): PolicyState {
        val (reason, schedule) = reasonAt(now)
        val on = reason.isOn
        return PolicyState(on, reason, schedule, nextFlip(now, on))
    }

    fun installsAllowedAt(now: Long): Boolean = policy.installsUntil.let { it != null && now < it }

    /** When the phone must look at the policy again, counting the end of an install window. */
    fun nextEvaluation(now: Long): Long? =
        listOfNotNull(stateAt(now).nextChange, policy.installsUntil?.takeIf { it > now }).minOrNull()

    private val PolicyReason.isOn get() = this == PolicyReason.ALLOW_UNTIL || this == PolicyReason.NO_RULE

    private fun reasonAt(at: Long): Pair<PolicyReason, Schedule?> {
        if (policy.blockUntil != null && at < policy.blockUntil) return PolicyReason.BLOCK_UNTIL to null
        if (policy.allowUntil != null && at < policy.allowUntil) return PolicyReason.ALLOW_UNTIL to null
        val period = periodsAround(at).firstOrNull { at in it.start until it.end }
        return if (period == null) PolicyReason.NO_RULE to null else PolicyReason.SCHEDULE to period.schedule
    }

    private fun nextFlip(now: Long, on: Boolean): Long? {
        var at = now
        var weekEnd: Long? = null
        while (true) {
            val (reason, _) = reasonAt(at)
            if (reason.isOn != on) return at
            // "Until" rules hold whatever the schedules say, so jump straight to their end.
            at = when (reason) {
                PolicyReason.BLOCK_UNTIL -> policy.blockUntil!!
                PolicyReason.ALLOW_UNTIL -> policy.allowUntil!!
                else -> {
                    val limit = weekEnd ?: (at + SEARCH_MILLIS).also { weekEnd = it }
                    nextBoundary(at)?.takeIf { it <= limit } ?: return null
                }
            }
        }
    }

    private fun nextBoundary(after: Long): Long? {
        val today = dateAt(after)
        return (-1L..8L).asSequence()
            .flatMap { periodsStarting(today.plusDays(it)) }
            .flatMap { sequenceOf(it.start, it.end) }
            .filter { it > after }
            .minOrNull()
    }

    /** A period lasts at most a day and an hour, so one in force now began today, yesterday or the day before. */
    private fun periodsAround(at: Long): Sequence<Period> {
        val today = dateAt(at)
        return (-2L..0L).asSequence().flatMap { periodsStarting(today.plusDays(it)) }
    }

    private fun periodsStarting(date: LocalDate): Sequence<Period> =
        active.asSequence().filter { date.dayOfWeek.value in it.days }.map { schedule ->
            val start = schedule.startTime!!
            val end = schedule.endTime!!
            val endDate = if (end <= start) date.plusDays(1) else date
            Period(schedule, instantOf(date, start), instantOf(endDate, end))
        }

    /** A time skipped by the clocks becomes the first instant after the gap. One that occurs twice is the first. */
    private fun instantOf(date: LocalDate, time: LocalTime): Long {
        val local = LocalDateTime.of(date, time)
        val offsets = zone.rules.getValidOffsets(local)
        return if (offsets.isEmpty()) {
            zone.rules.getTransition(local).instant.toEpochMilli()
        } else {
            local.toInstant(offsets.first()).toEpochMilli()
        }
    }

    private fun dateAt(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()

    private class Period(val schedule: Schedule, val start: Long, val end: Long)

    private companion object {
        /** Schedules repeat weekly. A day more allows for a clock change, two weeks for zones that skip a date. */
        const val SEARCH_MILLIS = 15L * 24 * 60 * 60 * 1000
    }
}
