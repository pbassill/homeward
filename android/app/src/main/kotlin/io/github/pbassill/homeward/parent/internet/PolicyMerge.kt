package io.github.pbassill.homeward.parent.internet

import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.Schedule

/** The parts of a policy that a parent thinks of as one thing. */
enum class Section { PAUSE, TIMES, CATEGORIES, EXTRA_SITES, BLOCKED_SITES, STRICT, INSTALLS, NUMBERS, TIME_ZONE }

/**
 * Puts two parents' edits of the same policy together. Lists are merged entry by entry, so that both
 * parents can add a website at once. Where both changed the very same thing, mine is taken and the
 * section is reported, so that a person can decide.
 */
object PolicyMerge {
    class Result(val policy: Policy, val conflicts: Set<Section>)

    fun merge(base: Policy, mine: Policy, theirs: Policy): Result {
        val conflicts = LinkedHashSet<Section>()
        fun <T> pick(section: Section, of: (Policy) -> T): T {
            val (before, ours, other) = Triple(of(base), of(mine), of(theirs))
            if (ours == before) return other
            if (other != before && other != ours) conflicts += section
            return ours
        }
        fun entries(of: (Policy) -> List<String>): List<String> {
            val removed = of(base).toSet() - of(mine).toSet()
            val added = of(mine).filter { it !in of(base) && it !in of(theirs) }
            return of(theirs).filter { it !in removed } + added
        }

        val pause = pick(Section.PAUSE) { it.blockUntil to it.allowUntil }
        val times = schedules(base, mine, theirs) { conflicts += Section.TIMES }
        val numbers = entries(Policy::sosSms)
        if (numbers.size > Policy.MAX_SMS_NUMBERS) conflicts += Section.NUMBERS
        val policy = theirs.copy(
            tz = pick(Section.TIME_ZONE, Policy::tz),
            schedules = times,
            blockUntil = pause.first,
            allowUntil = pause.second,
            categories = entries(Policy::categories),
            allowDomains = entries(Policy::allowDomains),
            blockDomains = entries(Policy::blockDomains),
            strictDns = pick(Section.STRICT, Policy::strictDns),
            installsUntil = pick(Section.INSTALLS, Policy::installsUntil),
            sosSms = if (numbers.size > Policy.MAX_SMS_NUMBERS) mine.sosSms else numbers,
        )
        return Result(policy, conflicts)
    }

    private fun schedules(base: Policy, mine: Policy, theirs: Policy, onConflict: () -> Unit): List<Schedule> {
        fun Policy.byId() = schedules.associateBy { it.id }
        val (before, ours, other) = Triple(base.byId(), mine.byId(), theirs.byId())
        return (other.keys + ours.keys).mapNotNull { id ->
            when {
                ours[id] == before[id] -> other[id]
                else -> {
                    if (other[id] != before[id] && other[id] != ours[id]) onConflict()
                    ours[id]
                }
            }
        }
    }

    /** Which sections say something different. The order of a list, the version and the time do not count. */
    fun differences(a: Policy, b: Policy): Set<Section> = buildSet {
        fun differ(of: (Policy) -> Any?) = of(a) != of(b)
        if (differ { it.blockUntil to it.allowUntil }) add(Section.PAUSE)
        if (differ { it.schedules.toSet() }) add(Section.TIMES)
        if (differ { it.categories.toSet() }) add(Section.CATEGORIES)
        if (differ { it.allowDomains.toSet() }) add(Section.EXTRA_SITES)
        if (differ { it.blockDomains.toSet() }) add(Section.BLOCKED_SITES)
        if (differ { it.strictDns }) add(Section.STRICT)
        if (differ { it.installsUntil }) add(Section.INSTALLS)
        if (differ { it.sosSms.toSet() }) add(Section.NUMBERS)
        if (differ { it.tz }) add(Section.TIME_ZONE)
    }

    /** The sections where something I changed, from [base] to [mine], is not what [now] says. */
    fun missing(base: Policy, mine: Policy, now: Policy): Set<Section> = differences(merge(base, mine, now).policy, now)
}
