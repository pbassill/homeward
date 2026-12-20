package io.github.pbassill.homeward.child

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class OkResult { SENT, WAITING, FAILED }

/** The "I'm OK" button. It must look the same whether or not an SOS is active. It never ends one. */
object ImOk {
    private const val WAIT_MILLIS = 8_000L

    fun payloadFor(active: ActiveSos?, now: Long): Payload =
        if (active == null) Payload.CheckIn(now) else Payload.SosSafe(active.sosId)

    suspend fun send(graph: Graph): OkResult = try {
        val queued = graph.link.send(payloadFor(graph.sosState.active.value, graph.clock.now()), Address.PARENTS)
        if (graph.link.awaitAccepted(queued.id, WAIT_MILLIS)) OkResult.SENT else OkResult.WAITING
    } catch (e: RuntimeException) {
        currentCoroutineContext().ensureActive()
        Logs.warn("could not say that the child is OK", e)
        OkResult.FAILED
    }
}
