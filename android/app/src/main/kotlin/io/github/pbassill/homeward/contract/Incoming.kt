package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Payload
import kotlin.math.abs

/**
 * A payload that has passed every check in PROTOCOL 4.3.
 *
 * @property sentAt the sender's clock, which may be wrong.
 * @property receivedAt the relay's clock. Show it beside [sentAt] when [clocksDisagree].
 */
data class Incoming(
    val id: String,
    val from: Peer,
    val to: String,
    val sentAt: Long,
    val receivedAt: Long,
    val payload: Payload,
) {
    val clocksDisagree: Boolean get() = abs(sentAt - receivedAt) > 2 * 60_000
}

/**
 * Deals with one payload type. Save what matters before returning: the message is not offered again
 * once this returns. If it throws, or takes more than 30 seconds, it is offered again later, so the
 * same [Incoming.id] can arrive twice.
 */
fun interface PayloadHandler {
    suspend fun handle(incoming: Incoming)
}
