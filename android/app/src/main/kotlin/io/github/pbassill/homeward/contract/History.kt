package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** When a phone saved a message, and when somebody opened it. Relay times. */
@Serializable
data class Receipt(val deliveredAt: Long? = null, val seenAt: Long? = null)

/**
 * @property receivedAt relay time, or null for a message sent from this phone.
 * @property receipts by device id, for messages sent from this phone or by the other parent.
 */
@Serializable
data class Message(
    val id: String,
    val from: String,
    val to: String,
    val text: String,
    val urgent: Boolean,
    val sentAt: Long,
    val receivedAt: Long? = null,
    val seenHere: Boolean = false,
    val receipts: Map<String, Receipt> = emptyMap(),
) {
    override fun toString(): String = "Message(urgent=$urgent)"
}

/**
 * Broadcasts sent and received, newest first. Empty until the first unlock after a reboot. The
 * foundation saves incoming messages and sends "delivered" receipts by itself.
 */
interface MessageHistory {
    val messages: StateFlow<List<Message>>

    /** Parent phones only. [to] is `Address.ALL`, `CHILDREN` or a device id. */
    suspend fun send(text: String, urgent: Boolean, to: String): Queued

    /** Call when the message has been on screen. Tells the parents. */
    suspend fun markSeen(id: String)
}

/**
 * One SOS as the parents see it.
 *
 * @property startedAt null if only later messages have arrived so far. Treat it as a real SOS.
 * @property locations oldest first.
 * @property safeAt the child pressed "I'm OK". This does not end the SOS.
 * @property seenBy parent device ids.
 */
@Serializable
data class Alert(
    val sosId: String,
    val child: String,
    val startedAt: Long? = null,
    val receivedAt: Long,
    val drill: Boolean = false,
    val locations: List<Loc> = emptyList(),
    val safeAt: Long? = null,
    val seenBy: Set<String> = emptySet(),
    val endedAt: Long? = null,
    val endedBy: String? = null,
) {
    val isActive: Boolean get() = endedAt == null
    val latestLocation: Loc? get() = locations.lastOrNull()
    override fun toString(): String = "Alert(active=$isActive, drill=$drill)"
}

/** SOS alerts on a parent phone, newest first. The foundation saves them as they arrive. */
interface AlertHistory {
    val alerts: StateFlow<List<Alert>>

    /** Tells the other parent that someone is on it. */
    suspend fun markSeen(sosId: String)

    /** Ends the SOS on the child's phone and for both parents. */
    suspend fun end(sosId: String)
}

/** The last things heard from a phone. Times are relay times. */
@Serializable
data class PeerState(
    val lastHeardAt: Long,
    val status: PhoneStatus? = null,
    val statusAt: Long? = null,
    val location: Loc? = null,
    val checkInAt: Long? = null,
) {
    override fun toString(): String = "PeerState"
}

interface PeerStates {
    /** By device id. */
    val states: StateFlow<Map<String, PeerState>>
}
