package io.github.pbassill.homeward.core.policy

import io.github.pbassill.homeward.core.encoding.Ids
import kotlinx.serialization.Serializable
import java.time.DateTimeException
import java.time.LocalTime
import java.time.ZoneId

/** One child's internet rules (PROTOCOL 7). Missing members take these defaults. */
@Serializable
data class Policy(
    val version: Long,
    val updatedAt: Long,
    val tz: String = "Europe/London",
    val schedules: List<Schedule> = emptyList(),
    val blockUntil: Long? = null,
    val allowUntil: Long? = null,
    val categories: List<String> = emptyList(),
    val allowDomains: List<String> = emptyList(),
    val blockDomains: List<String> = emptyList(),
    val strictDns: Boolean = false,
    val installsUntil: Long? = null,
    val sosSms: List<String> = emptyList(),
) {
    /**
     * Rules this policy breaks, in words that are safe to log. Domain lists are checked where they
     * are used, so one mistyped site cannot stop a bedtime from being applied.
     */
    fun problems(): List<String> = buildList {
        if (version < 1) add("version must be at least 1")
        if (zoneOrNull() == null) add("unknown time zone")
        if (schedules.size > MAX_SCHEDULES) add("too many schedules")
        if (schedules.any { !it.isValid() }) add("a schedule is not valid")
        if (sosSms.size > MAX_SMS_NUMBERS) add("too many phone numbers")
        if (sosSms.any { !phoneNumber.matches(it) }) add("a phone number is not in international format")
    }

    internal fun zoneOrNull(): ZoneId? = try {
        ZoneId.of(tz)
    } catch (_: DateTimeException) {
        null
    }

    /** Phone numbers and sites must not reach a log by accident. */
    override fun toString(): String = "Policy(version=$version)"

    companion object {
        const val MAX_SCHEDULES = 100
        const val MAX_SMS_NUMBERS = 4
        private val phoneNumber = Regex("\\+[1-9][0-9]{6,14}")

        fun isPhoneNumber(text: String): Boolean = phoneNumber.matches(text)
    }
}

/** A weekly period when the internet is off. [days] are ISO weekdays on which it starts. */
@Serializable
data class Schedule(
    val id: String,
    val label: String,
    val days: List<Int>,
    val start: String,
    val end: String,
    val enabled: Boolean = true,
) {
    fun isValid(): Boolean = Ids.isValid(id) && days.all { it in 1..7 } && startTime != null && endTime != null

    internal val startTime: LocalTime? get() = parseTime(start)
    internal val endTime: LocalTime? get() = parseTime(end)

    private fun parseTime(text: String): LocalTime? {
        if (!scheduleTime.matches(text)) return null
        return LocalTime.of(text.substring(0, 2).toInt(), text.substring(3, 5).toInt())
    }

}

private val scheduleTime = Regex("([01][0-9]|2[0-3]):[0-5][0-9]")
