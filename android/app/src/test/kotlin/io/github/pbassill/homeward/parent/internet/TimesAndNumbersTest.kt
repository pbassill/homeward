package io.github.pbassill.homeward.parent.internet

import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

class TimesAndNumbersTest {
    private val london = ZoneId.of("Europe/London")

    private fun at(text: String) = ZonedDateTime.of(java.time.LocalDateTime.parse(text), london).toInstant().toEpochMilli()

    private fun policy(vararg schedules: Schedule) = Policy(1, 1, schedules = schedules.toList())

    private fun daily(start: String, end: String, days: List<Int> = (1..7).toList()) = Schedule(Ids.random(), "", days, start, end)

    private fun DayPreview.text() = off.map { "${it.from}-${it.to ?: "midnight"}" }

    @Test
    fun `a night is split over two days`() {
        val week = WeekPreview.of(policy(daily("20:00", "07:00")), at("2026-01-14T12:00"))
        assertEquals(7, week.size)
        assertEquals(LocalDate.of(2026, 1, 14), week[0].date)
        week.forEach { assertEquals(listOf("00:00-07:00", "20:00-midnight"), it.text()) }
        assertEquals(7f / 24, week[0].off[0].end, 0.001f)
    }

    @Test
    fun `days with nothing set are on all day`() {
        // Wednesday 14 January, with bedtime on Wednesday only.
        val week = WeekPreview.of(policy(daily("20:00", "07:00", listOf(3))), at("2026-01-14T12:00"))
        assertEquals(listOf("20:00-midnight"), week[0].text())
        assertEquals(listOf("00:00-07:00"), week[1].text())
        assertTrue(week[2].off.isEmpty())
    }

    @Test
    fun `a pause counts and a whole day is called that`() {
        val now = at("2026-01-14T12:00")
        val week = WeekPreview.of(policy().copy(blockUntil = at("2026-01-16T09:00")), now)
        assertTrue(week[1].isOffAllDay)
        assertEquals(listOf("00:00-09:00"), week[2].text())
        assertFalse(week[2].isOffAllDay)
    }

    @Test
    fun `a pause says nothing about the hours before it`() {
        val now = at("2026-01-14T12:00")
        val off = WeekPreview.of(policy(daily("20:00", "07:00")).copy(blockUntil = at("2026-01-14T14:00")), now)
        assertEquals(listOf("00:00-07:00", "12:00-14:00", "20:00-midnight"), off[0].text())
        val on = WeekPreview.of(policy(daily("20:00", "07:00")).copy(allowUntil = at("2026-01-15T09:00")), now)
        assertEquals(listOf("00:00-07:00"), on[0].text())
        assertEquals(listOf("20:00-midnight"), on[1].text())
        val night = WeekPreview.of(policy(daily("20:00", "07:00")).copy(blockUntil = at("2026-01-14T23:00")), at("2026-01-14T21:00"))
        assertEquals("it is one stretch", listOf("00:00-07:00", "20:00-midnight"), night[0].text())
    }

    @Test
    fun `the days on which the clocks change are drawn right`() {
        val spring = WeekPreview.of(policy(daily("20:00", "07:00")), at("2026-03-29T12:00"))[0]
        assertEquals(listOf("00:00-07:00", "20:00-midnight"), spring.text())
        // Six real hours have gone by at seven, of twenty-three.
        assertEquals(6f / 23, spring.off[0].end, 0.001f)
        val autumn = WeekPreview.of(policy(daily("20:00", "07:00")), at("2026-10-25T12:00"))[0]
        assertEquals(8f / 25, autumn.off[0].end, 0.001f)
    }

    @Test
    fun `until a time means the next time the clock says it`() {
        val now = at("2026-01-14T19:00")
        assertEquals(at("2026-01-14T20:00"), Until.next(LocalTime.of(20, 0), now, london))
        assertEquals(at("2026-01-15T07:00"), Until.next(LocalTime.of(7, 0), now, london))
        assertEquals(at("2026-01-15T19:00"), Until.next(LocalTime.of(19, 0), now, london))
    }

    @Test
    fun `phone numbers are put into the form that can be texted`() {
        for (typed in listOf("07700 900123", "+44 7700 900123", "0044 7700-900123", "+44 (0)7700 900123", "(07700) 900.123")) {
            assertEquals("+447700900123", BackupNumber.parse(typed))
        }
        assertEquals("+12025550123", BackupNumber.parse("+1 202 555 0123"))
        for (typed in listOf("", "7700 900123", "0770", "+44", "parent", "+447700900123x")) assertNull(typed, BackupNumber.parse(typed))
    }
}
