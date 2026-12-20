package io.github.pbassill.homeward.guard.policy

import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.PolicyClock
import io.github.pbassill.homeward.core.web.SiteCategories
import io.github.pbassill.homeward.core.web.WebAllowList
import io.github.pbassill.homeward.core.web.WebAllowListBuilder
import io.github.pbassill.homeward.guard.vpn.TunnelMode

/**
 * What the phone should be doing at one moment.
 *
 * @property until when [mode] will change by itself, or null if it will not.
 * @property nextLook when to decide again.
 */
data class Decision(val mode: TunnelMode, val installsAllowed: Boolean, val until: Long?, val nextLook: Long?)

/**
 * A phone that has had no policy yet has its internet on and its apps fixed. Its browser opens nothing,
 * because no site has been allowed.
 */
fun decide(policy: Policy?, now: Long): Decision {
    if (policy == null) return Decision(TunnelMode.FILTER, installsAllowed = false, until = null, nextLook = null)
    val clock = PolicyClock(policy)
    val state = clock.stateAt(now)
    return Decision(
        mode = if (state.internetOn) TunnelMode.FILTER else TunnelMode.BLOCK,
        installsAllowed = clock.installsAllowedAt(now),
        until = state.nextChange,
        nextLook = clock.nextEvaluation(now),
    )
}

/**
 * The sites in force. If a new list is too long for the browser, the last good one stays, and with none
 * before it nothing is allowed.
 *
 * @property tooLong whether [list] is not what the policy asks for.
 */
data class WebDecision(val list: WebAllowList, val tooLong: Boolean)

fun decideWeb(policy: Policy?, lastGood: WebAllowList?, categories: SiteCategories = SiteCategories.builtIn): WebDecision {
    val nothing = WebAllowList(emptyList(), emptyList())
    if (policy == null) return WebDecision(nothing, tooLong = false)
    val wanted = WebAllowListBuilder.build(policy, categories).list
    return WebDecision(wanted ?: lastGood ?: nothing, tooLong = wanted == null)
}
