package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.location.metresBetween
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

/** Sends one text message. Returns whether the network took it. */
fun interface TextSender {
    suspend fun send(number: String, text: String): Boolean
}

/**
 * What has been texted, so that a restart does not repeat it. It holds no place and no number.
 *
 * @property freshPlace whether the last one said where the child was during the SOS, not before it.
 */
@Serializable
data class TextsSent(val sosId: String = "", val at: Long = 0, val freshPlace: Boolean = false)

/**
 * Texts the parents if the relay has not taken the alert within 20 seconds. While that lasts, it texts again
 * when there is a first real place to tell, and then at most every 15 minutes, if the child has moved.
 */
class TextPart(
    private val numbers: () -> List<String>,
    private val sender: TextSender,
    private val textFor: (SosRef, Loc?) -> String,
    private val location: () -> LocationControl,
    private val clock: Clock,
    private val problems: Problems,
    stores: Stores,
) : SosPart {
    private val sent = stores.open("sos-texts", StoreArea.DEVICE, TextsSent.serializer(), TextsSent())

    override suspend fun run(session: SosSession, working: () -> Unit) {
        val left = (session.sos.startedAt + GRACE_MILLIS - clock.now()).coerceIn(LEAST_GRACE_MILLIS, GRACE_MILLIS)
        if (!acceptedWithin(session, left)) textUntilAccepted(session)
        problems.set(StatusProblem.SOS_SMS_FAILED, false)
        working()
        awaitCancellation()
    }

    private suspend fun textUntilAccepted(session: SosSession) {
        var place: Loc? = null
        var waiting = emptyList<String>()
        do {
            val now = location().last.value
            if (waiting.isEmpty() && isDue(session.sos, now, place)) waiting = numbers()
            if (waiting.isNotEmpty()) {
                val text = textFor(session.sos, now)
                val failed = waiting.filterNot { trySend(it, text) }
                if (failed.size < waiting.size) {
                    place = now
                    sent.update { TextsSent(session.sosId, clock.now(), isFresh(session.sos, now)) }
                }
                waiting = failed
                problems.set(StatusProblem.SOS_SMS_FAILED, failed.isNotEmpty())
            }
        } while (!acceptedWithin(session, RECHECK_MILLIS))
    }

    /** One number that cannot be texted must not keep the others from it. */
    private suspend fun trySend(number: String, text: String): Boolean = try {
        sender.send(number, text)
    } catch (e: RuntimeException) {
        currentCoroutineContext().ensureActive()
        Logs.warn("could not send a text message", e)
        false
    }

    private fun isDue(sos: SosRef, now: Loc?, place: Loc?): Boolean {
        val last = sent.value.value
        if (last.sosId != sos.sosId) return true
        if (!last.freshPlace) return isFresh(sos, now)
        val moved = place == null || (now != null && metresBetween(place, now) >= MOVED_METRES)
        return moved && clock.now() - last.at >= REPEAT_MILLIS
    }

    private fun isFresh(sos: SosRef, loc: Loc?) = loc != null && loc.at >= sos.startedAt - FRESH_MILLIS

    private suspend fun acceptedWithin(session: SosSession, millis: Long): Boolean =
        session.accepted.value || withTimeoutOrNull(millis) { session.accepted.first { it } } != null

    private companion object {
        const val GRACE_MILLIS = 20_000L

        /** After a restart the alert may have been accepted long ago, and it takes a moment to find that out. */
        const val LEAST_GRACE_MILLIS = 5_000L
        const val RECHECK_MILLIS = 30_000L
        const val REPEAT_MILLIS = 15 * 60_000L
        const val FRESH_MILLIS = 60_000L
        const val MOVED_METRES = 200.0
    }
}
