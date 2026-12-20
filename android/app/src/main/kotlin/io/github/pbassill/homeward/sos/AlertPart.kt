package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/** Tells the parents. The link keeps trying by itself once the alert is queued. */
class AlertPart(
    private val link: Link,
    private val state: SosState,
    private val location: () -> LocationControl,
    private val problems: Problems,
) : SosPart {
    override suspend fun run(session: SosSession, working: () -> Unit) {
        val id = session.startEnvelope ?: savedEnvelope(session) ?: queue(session)
        session.startEnvelope = id
        working()
        while (!link.awaitAccepted(id, LATE_MILLIS)) {
            problems.set(StatusProblem.SOS_NOT_RECEIVED_BY_RELAY, true)
            delay(1_000)
        }
        session.accepted.value = true
        problems.set(StatusProblem.SOS_NOT_RECEIVED_BY_RELAY, false)
        awaitCancellation()
    }

    private fun savedEnvelope(session: SosSession) =
        state.active.value?.takeIf { it.sosId == session.sosId }?.startEnvelope

    /** Uses the place already known, if any. It never waits for a new one. */
    private suspend fun queue(session: SosSession): String {
        val sos = session.sos
        val queued = link.send(Payload.SosStart(sos.sosId, sos.startedAt, location().last.value, sos.drill), Address.PARENTS)
        // Kept before saving it, so that a save that fails does not send a second alert.
        session.startEnvelope = queued.id
        // An envelope that could not be saved is gone after a restart, and then the alert must be sent again.
        if (queued.saved) state.update(sos.sosId) { it.copy(startEnvelope = queued.id) }
        return queued.id
    }

    private companion object {
        const val LATE_MILLIS = 20_000L
    }
}
