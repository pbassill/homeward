package io.github.pbassill.homeward.parent

import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.PolicyClock
import io.github.pbassill.homeward.core.protocol.FilterState

/** What a parent may honestly be told about a child's internet. */
enum class InternetNow {
    /** The phone has never said. */
    UNKNOWN,
    ON,
    OFF,

    /** The phone has not spoken since the rules changed over. This is what the timetable says. */
    SHOULD_BE_ON,
    SHOULD_BE_OFF,

    /** The phone says the opposite of what its own rules say. */
    WRONGLY_ON,
    WRONGLY_OFF,

    /** The phone says its internet rules are not running. */
    NOT_ENFORCED,
}

/**
 * @property until when it next changes, if that is known.
 * @property rulesWaiting the phone has not applied the newest rules yet.
 */
data class InternetView(val now: InternetNow, val until: Long? = null, val rulesWaiting: Boolean = false)

object ChildSummary {
    /** With no word for this long, "last heard from" turns into a warning. */
    const val QUIET_MILLIS = 60 * 60_000L

    fun isQuiet(state: PeerState?, now: Long): Boolean = state == null || now - state.lastHeardAt > QUIET_MILLIS

    fun internet(policy: Policy?, phone: PeerState?, now: Long): InternetView {
        val status = phone?.status ?: return InternetView(InternetNow.UNKNOWN, rulesWaiting = policy != null)
        val waiting = policy != null && status.policyVersion != policy.version
        if (status.filter == FilterState.OFF) return InternetView(InternetNow.NOT_ENFORCED, rulesWaiting = waiting)
        val saysOn = status.filter == FilterState.ON
        val reported = if (saysOn) InternetNow.ON else InternetNow.OFF
        if (policy == null || waiting || policy.problems().isNotEmpty()) return InternetView(reported, rulesWaiting = waiting)

        val clock = PolicyClock(policy)
        val expected = clock.stateAt(now)
        if (expected.internetOn == saysOn) return InternetView(reported, expected.nextChange)
        val wasRightThen = clock.stateAt(phone.statusAt ?: status.at).internetOn == saysOn
        val view = when {
            wasRightThen -> if (expected.internetOn) InternetNow.SHOULD_BE_ON else InternetNow.SHOULD_BE_OFF
            else -> if (saysOn) InternetNow.WRONGLY_ON else InternetNow.WRONGLY_OFF
        }
        return InternetView(view, expected.nextChange)
    }
}
