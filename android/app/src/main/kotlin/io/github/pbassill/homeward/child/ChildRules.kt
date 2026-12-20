package io.github.pbassill.homeward.child

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.policy.PolicyClock
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.serialization.builtins.nullable
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** The newest policy, so that the child can see when the internet changes. The guard is what enforces it. */
class ChildRules(stores: Stores) {
    private val store = stores.open("child-rules", StoreArea.DEVICE, Policy.serializer().nullable, null)
    val policy get() = store.value

    suspend fun onPolicy(incoming: Incoming) {
        val policy = (incoming.payload as? Payload.SetPolicy)?.policy ?: return
        val saved = store.update { if (policy.version > (it?.version ?: 0)) policy else it }
        // They are only for the screen, and must not hold up what comes after.
        if (!saved) Logs.warn("the rules are known but not saved")
    }
}

enum class Day { TODAY, TOMORROW, LATER }

/**
 * @property on null if this phone does not know.
 * @property until when that changes, or null if it does not, or is not known.
 */
data class InternetNow(val on: Boolean?, val until: ZonedDateTime? = null, val day: Day = Day.LATER)

/** What is true comes from the guard. The policy only adds when it changes, and only if the two agree. */
fun internetNow(health: GuardHealth, policy: Policy?, now: Long): InternetNow {
    val on = when (health.filter) {
        null -> return InternetNow(null)
        FilterState.BLOCKED -> false
        FilterState.ON, FilterState.OFF -> true
    }
    if (policy == null || policy.version != health.policyVersion || policy.problems().isNotEmpty()) return InternetNow(on)
    val state = PolicyClock(policy).stateAt(now)
    val change = state.nextChange?.takeIf { state.internetOn == on } ?: return InternetNow(on)
    val zone = ZoneId.of(policy.tz)
    val until = Instant.ofEpochMilli(change).atZone(zone)
    val day = when (ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), until.toLocalDate())) {
        0L -> Day.TODAY
        1L -> Day.TOMORROW
        else -> Day.LATER
    }
    return InternetNow(on, until, day)
}
