package io.github.pbassill.homeward.core.policy

import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** In 2026 the UK clocks go forward on Sunday 29 March at 01:00 UTC and back on Sunday 25 October at 01:00 UTC. */
class PolicyClockTest {
    private val everyDay = (1..7).toList()

    private fun london(text: String) = LocalDateTime.parse(text).atZone(ZoneId.of("Europe/London")).toInstant().toEpochMilli()
    private fun utc(text: String) = Instant.parse(text).toEpochMilli()
    private fun schedule(start: String, end: String, days: List<Int> = everyDay, enabled: Boolean = true) =
        Schedule(Ids.random(), "Test", days, start, end, enabled)

    private fun clock(vararg schedules: Schedule, block: Long? = null, allow: Long? = null, tz: String = "Europe/London") =
        PolicyClock(Policy(1, 0, tz = tz, schedules = schedules.toList(), blockUntil = block, allowUntil = allow))

    private fun PolicyClock.check(at: Long, on: Boolean, reason: PolicyReason, next: Long?) {
        val state = stateAt(at)
        assertEquals("internet", on, state.internetOn)
        assertEquals(reason, state.reason)
        assertEquals("next change", next?.let(Instant::ofEpochMilli), state.nextChange?.let(Instant::ofEpochMilli))
        assertEquals(reason == PolicyReason.SCHEDULE, state.schedule != null)
    }

    @Test
    fun `no rules means always on`() = clock().check(london("2026-01-05T12:00"), true, PolicyReason.NO_RULE, null)

    @Test
    fun `a period in one day includes its start and not its end`() {
        val clock = clock(schedule("09:00", "15:00", listOf(1))) // Monday
        clock.check(london("2026-01-05T08:59"), true, PolicyReason.NO_RULE, london("2026-01-05T09:00"))
        clock.check(london("2026-01-05T09:00"), false, PolicyReason.SCHEDULE, london("2026-01-05T15:00"))
        clock.check(london("2026-01-05T14:59:59"), false, PolicyReason.SCHEDULE, london("2026-01-05T15:00"))
        clock.check(london("2026-01-05T15:00"), true, PolicyReason.NO_RULE, london("2026-01-12T09:00"))
    }

    @Test
    fun `overnight periods belong to the day they start`() {
        val clock = clock(schedule("20:00", "07:00", listOf(5))) // Friday
        clock.check(london("2026-01-09T06:00"), true, PolicyReason.NO_RULE, london("2026-01-09T20:00"))
        clock.check(london("2026-01-09T23:00"), false, PolicyReason.SCHEDULE, london("2026-01-10T07:00"))
        clock.check(london("2026-01-10T06:59"), false, PolicyReason.SCHEDULE, london("2026-01-10T07:00"))
        clock.check(london("2026-01-10T20:00"), true, PolicyReason.NO_RULE, london("2026-01-16T20:00"))
    }

    @Test
    fun `Sunday night runs into Monday`() {
        val clock = clock(schedule("20:00", "07:00", listOf(7)))
        clock.check(london("2026-01-12T03:00"), false, PolicyReason.SCHEDULE, london("2026-01-12T07:00"))
    }

    @Test
    fun `equal times mean a whole day`() {
        val one = clock(schedule("08:00", "08:00", listOf(3))) // Wednesday
        one.check(london("2026-01-07T08:00"), false, PolicyReason.SCHEDULE, london("2026-01-08T08:00"))
        one.check(london("2026-01-08T08:00"), true, PolicyReason.NO_RULE, london("2026-01-14T08:00"))
        clock(schedule("00:00", "00:00")).check(london("2026-01-07T12:00"), false, PolicyReason.SCHEDULE, null)
    }

    @Test
    fun `touching and overlapping periods count as one`() {
        val clock = clock(schedule("09:00", "12:00"), schedule("12:00", "15:00"), schedule("14:00", "16:00"))
        clock.check(london("2026-01-05T10:00"), false, PolicyReason.SCHEDULE, london("2026-01-05T16:00"))
    }

    @Test
    fun `disabled and empty schedules do nothing`() =
        clock(schedule("00:00", "00:00", enabled = false), schedule("00:00", "00:00", days = emptyList()))
            .check(london("2026-01-05T12:00"), true, PolicyReason.NO_RULE, null)

    @Test
    fun `a start or end skipped by the clocks moves to the first real time`() {
        clock(schedule("01:30", "06:00")).check(
            utc("2026-03-29T00:59:59Z"), true, PolicyReason.NO_RULE, utc("2026-03-29T01:00:00Z"),
        )
        clock(schedule("20:00", "01:30")).check(
            london("2026-03-28T23:00"), false, PolicyReason.SCHEDULE, utc("2026-03-29T01:00:00Z"),
        )
        // Both ends fall in the missing hour, so nothing is left of the period that day.
        clock(schedule("01:10", "01:50", listOf(7))).check(
            utc("2026-03-29T00:30:00Z"), true, PolicyReason.NO_RULE, london("2026-04-05T01:10"),
        )
    }

    @Test
    fun `a time that happens twice is the first one`() {
        clock(schedule("01:30", "06:00")).check(
            utc("2026-10-25T00:29:00Z"), true, PolicyReason.NO_RULE, utc("2026-10-25T00:30:00Z"),
        )
        clock(schedule("20:00", "01:30")).check(
            utc("2026-10-25T00:00:00Z"), false, PolicyReason.SCHEDULE, utc("2026-10-25T00:30:00Z"),
        )
        clock(schedule("20:00", "01:30")).check(
            utc("2026-10-25T01:00:00Z"), true, PolicyReason.NO_RULE, utc("2026-10-25T20:00:00Z"),
        )
    }

    @Test
    fun `bedtime keeps wall-clock times across a clock change`() {
        val clock = clock(schedule("20:00", "07:00"))
        clock.check(london("2026-03-28T22:00"), false, PolicyReason.SCHEDULE, utc("2026-03-29T06:00:00Z"))
        clock.check(london("2026-10-24T22:00"), false, PolicyReason.SCHEDULE, utc("2026-10-25T07:00:00Z"))
    }

    @Test
    fun `block beats allow, and allow beats schedules`() {
        val now = london("2026-01-05T10:00")
        val noon = london("2026-01-05T12:00")
        val one = london("2026-01-05T13:00")
        val school = schedule("09:00", "15:00")
        clock(school, block = noon, allow = one).check(now, false, PolicyReason.BLOCK_UNTIL, noon)
        clock(school, allow = one).check(now, true, PolicyReason.ALLOW_UNTIL, one)
        clock(block = noon).check(now, false, PolicyReason.BLOCK_UNTIL, noon)
        clock(block = now, allow = now).check(now, true, PolicyReason.NO_RULE, null)
    }

    @Test
    fun `an until that ends inside a schedule carries on into it`() {
        val now = london("2026-01-05T10:00")
        clock(schedule("09:00", "15:00"), block = london("2026-01-05T12:00"))
            .check(now, false, PolicyReason.BLOCK_UNTIL, london("2026-01-05T15:00"))
        clock(schedule("20:00", "07:00"), allow = london("2026-01-05T12:00"))
            .check(now, true, PolicyReason.ALLOW_UNTIL, london("2026-01-05T20:00"))
    }

    @Test
    fun `an until far in the future is still found`() {
        val end = london("2126-01-05T21:00")
        clock(schedule("20:00", "07:00"), block = end)
            .check(london("2026-01-05T10:00"), false, PolicyReason.BLOCK_UNTIL, london("2126-01-06T07:00"))
    }

    @Test
    fun `the next change is exactly when the state flips, all year round`() {
        val clock = clock(schedule("20:00", "07:00", listOf(1, 2, 3, 4, 7)), schedule("01:30", "02:30"), schedule("09:00", "15:30", (1..5).toList()))
        var at = london("2026-01-01T00:00")
        var flips = 0
        while (at < london("2027-01-01T00:00")) {
            val state = clock.stateAt(at)
            val next = checkNotNull(state.nextChange)
            assertTrue(next > at)
            assertEquals(state.internetOn, clock.stateAt(next - 1).internetOn)
            assertEquals(!state.internetOn, clock.stateAt(next).internetOn)
            at = next
            flips++
        }
        assertTrue("$flips", flips > 1_000)
    }

    @Test
    fun `install window`() {
        val clock = PolicyClock(Policy(1, 0, installsUntil = 1_000))
        assertTrue(clock.installsAllowedAt(999))
        assertFalse(clock.installsAllowedAt(1_000))
        assertFalse(clock().installsAllowedAt(0))
        assertEquals(1_000L, clock.nextEvaluation(0))
        assertNull(clock.nextEvaluation(1_000))
    }

    @Test
    fun `missing members take the documented defaults`() {
        val policy = HomewardJson.decodeFromString(Policy.serializer(), """{"version":3,"updatedAt":4,"future":{}}""")
        assertEquals(Policy(3, 4), policy)
        assertEquals("Europe/London", policy.tz)
    }

    @Test
    fun `bad policies are named, not applied`() {
        val bad = listOf(
            Policy(0, 0),
            Policy(1, 0, tz = "Mars/Olympus"),
            Policy(1, 0, schedules = listOf(schedule("24:00", "07:00"))),
            Policy(1, 0, schedules = listOf(schedule("7:00", "08:00"))),
            Policy(1, 0, schedules = listOf(schedule("07:00", "08:00", listOf(0)))),
            Policy(1, 0, sosSms = listOf("07700900123")),
            Policy(1, 0, sosSms = List(5) { "+447700900123" }),
        )
        for (policy in bad) {
            assertTrue(policy.problems().isNotEmpty())
            assertThrows(IllegalArgumentException::class.java) { PolicyClock(policy) }
        }
    }
}
