package io.github.pbassill.homeward.parent.internet

import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.Schedule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyMergeTest {
    private val bedtime = Schedule(Ids.random(), "Bedtime", listOf(1, 2), "20:00", "07:00")
    private val base = Policy(
        3, 1, schedules = listOf(bedtime), categories = listOf("news"), allowDomains = listOf("a.example", "b.example"),
    )

    @Test
    fun `changes to different things are both kept`() {
        val mine = base.copy(allowDomains = listOf("a.example", "b.example", "mine.example"), strictDns = true)
        val theirs = base.copy(version = 4, allowDomains = listOf("b.example", "theirs.example"), blockUntil = 99)
        val result = PolicyMerge.merge(base, mine, theirs)
        assertEquals(emptySet<Section>(), result.conflicts)
        assertEquals(listOf("b.example", "theirs.example", "mine.example"), result.policy.allowDomains)
        assertTrue(result.policy.strictDns)
        assertEquals(99L, result.policy.blockUntil)
    }

    @Test
    fun `the same thing changed in two ways is reported`() {
        val result = PolicyMerge.merge(base, base.copy(blockUntil = 5), base.copy(blockUntil = 9))
        assertEquals(setOf(Section.PAUSE), result.conflicts)
        assertEquals(5L, result.policy.blockUntil)
    }

    @Test
    fun `the same change made twice is no conflict`() {
        val change = base.copy(blockUntil = 5, schedules = emptyList())
        assertEquals(emptySet<Section>(), PolicyMerge.merge(base, change, change).conflicts)
    }

    @Test
    fun `times are merged one by one`() {
        val school = Schedule(Ids.random(), "School", listOf(1), "09:00", "15:00")
        val later = bedtime.copy(start = "21:00")
        val both = PolicyMerge.merge(base, base.copy(schedules = listOf(bedtime, school)), base.copy(schedules = listOf(later)))
        assertEquals(setOf(later, school), both.policy.schedules.toSet())
        assertTrue(both.conflicts.isEmpty())

        val clash = PolicyMerge.merge(base, base.copy(schedules = emptyList()), base.copy(schedules = listOf(later)))
        assertEquals(setOf(Section.TIMES), clash.conflicts)
        assertTrue(clash.policy.schedules.isEmpty())
    }

    @Test
    fun `numbers that do not fit together are reported and not cut short`() {
        val mine = base.copy(sosSms = (1..3).map { "+44770090000$it" })
        val theirs = base.copy(sosSms = (4..6).map { "+44770090000$it" })
        val result = PolicyMerge.merge(base, mine, theirs)
        assertEquals(setOf(Section.NUMBERS), result.conflicts)
        assertEquals(mine.sosSms, result.policy.sosSms)
    }

    @Test
    fun `what is missing is only what I changed`() {
        val mine = base.copy(strictDns = true, categories = listOf("news", "maps"))
        val now = base.copy(version = 9, categories = listOf("maps"), allowDomains = emptyList())
        assertEquals(setOf(Section.STRICT), PolicyMerge.missing(base, mine, now))
    }
}
