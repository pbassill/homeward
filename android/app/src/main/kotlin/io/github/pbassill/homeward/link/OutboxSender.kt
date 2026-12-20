package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.core.protocol.Envelope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Empties one [lane] of the outbox, for ever. [urgent] shortens every wait. */
class OutboxSender(
    private val outbox: Outbox,
    private val lane: Lane,
    private val nudges: Nudges,
    private val backoff: Backoff,
    private val urgent: () -> Boolean,
    private val hasLeft: (deviceId: String) -> Boolean = { false },
    private val post: suspend (Envelope) -> Unit,
) {
    suspend fun run(): Nothing {
        while (true) {
            val nudge = nudges.count
            val additions = outbox.added.value
            val envelope = outbox.next(lane)
            if (envelope == null) {
                waitForWork(additions)
                continue
            }
            val wait = attempt(envelope) ?: continue
            nudges.waitFor(wait, since = nudge)
        }
    }

    /** Returns how long to wait before anything else in this lane is tried, or null to carry on at once. */
    private suspend fun attempt(envelope: Envelope): Long? {
        try {
            post(envelope)
        } catch (e: IOException) {
            return backoff.next(hurry)
        } catch (e: RelayException) {
            if (isWorthRetrying(e.status)) return backoff.next(hurry, e.retryAfterMillis)
            Logs.warn("the relay refused an envelope: ${e.status} ${e.code}")
            // The relay and our own verified roster agree that nobody is there to receive it.
            val pointless = e.code == UNKNOWN_RECIPIENT && hasLeft(envelope.to)
            // Otherwise an SOS is never given up on, but one the relay dislikes must not hold up the rest.
            if (lane == Lane.SOS && !pointless) outbox.putOff(envelope.id, SOS_RETRY_MILLIS) else outbox.refused(envelope.id)
            return null
        }
        backoff.reset()
        outbox.accepted(envelope.id)
        return null
    }

    private val hurry get() = lane == Lane.SOS || urgent()

    private suspend fun waitForWork(additions: Int) {
        val due = outbox.millisUntilDue(lane) ?: Long.MAX_VALUE
        withTimeoutOrNull(due) { outbox.added.first { it != additions } }
    }

    private companion object {
        const val SOS_RETRY_MILLIS = 5_000L
        const val UNKNOWN_RECIPIENT = "unknown_recipient"
    }
}

/** PROTOCOL 8.6. Anything else the relay says no to, it will say no to again. */
internal fun isWorthRetrying(status: Int): Boolean =
    status == 401 || status == 408 || status == 429 || status >= 500 || status in 200..399
