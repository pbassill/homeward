package io.github.pbassill.homeward.child

import android.content.Context
import android.os.BatteryManager
import io.github.pbassill.homeward.BuildConfig
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.SosNow
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the parents should know about this phone. */
data class Condition(val policyVersion: Long, val filter: FilterState, val problems: List<String>, val sos: SosNow? = null)

/** If the guard does not know what it is doing, that counts as no filter: never claim a protection that may not be there. */
fun conditionOf(health: GuardHealth, problems: Set<StatusProblem>, sos: ActiveSos? = null) = Condition(
    health.policyVersion,
    health.filter ?: FilterState.OFF,
    (problems + health.problems).sorted().map { it.name },
    sos?.let { SosNow(it.sosId, it.drill) },
)

/** Sends this phone's status to the parents when it changes, and every half hour in any case. */
class StatusReporter(context: Context, private val graph: Graph) {
    private val battery = context.getSystemService(BatteryManager::class.java)

    /** What the parents were last told about an SOS. They wait for it, so any change of it goes at once. */
    private var told: SosNow? = null

    /** How many times a parent has asked, and how many of those have been answered. */
    private val asked = MutableStateFlow(0)
    private var answered = 0

    /** Says at once how things are, although nothing may have changed: a parent may have missed it. */
    fun answer() = asked.update { it + 1 }

    fun start() {
        graph.scope.launch {
            combine(
                graph.family.info, graph.guard.health, graph.problems.current, graph.sosState.active,
            ) { family, health, problems, sos ->
                if (family?.self?.role == Role.CHILD) conditionOf(health, problems, sos) else null
            }.combine(asked, ::Pair).distinctUntilChanged()
                .collectLatest { (condition, asked) -> if (condition != null) keepSending(condition, asked) }
        }
    }

    private suspend fun keepSending(condition: Condition, asked: Int) {
        // Several things often change at once, above all at a start.
        if (condition.sos == told && asked == answered) delay(SETTLE_MILLIS)
        while (true) {
            val sent = send(condition)
            if (sent) answered = asked
            delay(if (sent) REPEAT_MILLIS else RETRY_MILLIS)
        }
    }

    private suspend fun send(condition: Condition): Boolean = try {
        val status = PhoneStatus(
            at = graph.clock.now(),
            policyVersion = condition.policyVersion,
            filter = condition.filter,
            problems = condition.problems,
            battery = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100),
            appVersion = BuildConfig.VERSION_NAME,
            sos = condition.sos,
        )
        graph.link.send(Payload.Status(status), Address.PARENTS)
        told = condition.sos
        true
    } catch (e: RuntimeException) {
        currentCoroutineContext().ensureActive()
        Logs.warn("could not send the status", e)
        false
    }

    private companion object {
        const val SETTLE_MILLIS = 3_000L
        const val RETRY_MILLIS = 60_000L
        const val REPEAT_MILLIS = 30 * 60_000L
    }
}
