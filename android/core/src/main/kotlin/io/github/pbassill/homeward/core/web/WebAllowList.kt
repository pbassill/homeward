package io.github.pbassill.homeward.core.web

import io.github.pbassill.homeward.core.policy.Policy

/**
 * The sites a child's browser may open. [allow] and [block] are normalised, sorted and minimal.
 * [block] holds only exceptions inside an allowed site; everything not in [allow] is blocked anyway.
 */
data class WebAllowList(val allow: List<String>, val block: List<String>) {
    /** Used for DNS filtering, where [host] may come straight from a packet. */
    fun allows(host: String): Boolean {
        val normal = Domains.normaliseHost(host) ?: return false
        return allow.any { Domains.covers(it, normal) } && block.none { Domains.covers(it, normal) }
    }

    companion object {
        /** Chromium ignores list entries past this number, so a longer list would silently lose sites. */
        const val MAX_ENTRIES = 1_000
    }
}

/**
 * @property list null when the list is too long to apply, in which case [size] says how long it was.
 * @property unusable entries in the policy that were left out, with the reason.
 * @property unknownCategories category names this version of the app does not have.
 */
data class WebAllowListResult(
    val list: WebAllowList?,
    val size: Int,
    val unusable: Map<String, DomainProblem>,
    val unknownCategories: List<String>,
)

object WebAllowListBuilder {
    fun build(policy: Policy, categories: SiteCategories): WebAllowListResult {
        val unusable = LinkedHashMap<String, DomainProblem>()
        fun usable(entries: List<String>) = entries.mapNotNull { entry ->
            when (val result = Domains.parseEntry(entry)) {
                is DomainResult.Ok -> result.domain
                is DomainResult.Bad -> null.also { unusable[entry] = result.problem }
            }
        }

        val blocked = minimal(usable(policy.blockDomains))
        val wanted = policy.categories.flatMap(categories::hostsIn) + usable(policy.allowDomains)
        val allow = minimal(wanted.filter { host -> blocked.none { Domains.covers(it, host) } })
        val exceptions = blocked.filter { block -> allow.any { Domains.covers(it, block) } }
        // The browser's block list also holds "*", so it has room for one entry fewer.
        val fits = allow.size <= WebAllowList.MAX_ENTRIES && exceptions.size < WebAllowList.MAX_ENTRIES
        return WebAllowListResult(
            list = if (fits) WebAllowList(allow, exceptions) else null,
            size = maxOf(allow.size, exceptions.size),
            unusable = unusable,
            unknownCategories = policy.categories.filterNot(categories::has),
        )
    }

    /** Drops entries that a shorter entry already covers. */
    private fun minimal(entries: List<String>): List<String> {
        val kept = HashSet<String>()
        for (entry in entries.distinct().sortedBy { it.length }) {
            if (parentsOf(entry).none { it in kept }) kept += entry
        }
        return kept.sorted()
    }

    private fun parentsOf(host: String): Sequence<String> =
        generateSequence(host) { it.substringAfter('.', "").ifEmpty { null } }.drop(1)
}
