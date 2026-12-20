package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlin.math.abs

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

/** A place, and when the relay received it. The child's clock may be wrong, so its own time is not enough. */
@Serializable
data class Sighting(val loc: Loc, val receivedAt: Long) {
    /** The place's own time and the relay's are far enough apart that both should be shown. */
    val isLate: Boolean get() = abs(receivedAt - loc.at) > DISAGREE_MILLIS

    override fun toString(): String = "Sighting"
}

/** From here on, a phone's time is shown with the relay's beside it (PROTOCOL 4.3). */
const val DISAGREE_MILLIS = 2 * 60_000L

private const val ON_ITS_WAY_MILLIS = 5_000L

/** Whether the child's phone has stopped recording, which only that phone can say. */
enum class Stopping {
    /** No parent has ended it. */
    NOT_ASKED,

    /** Ended here, and nothing has been heard from the phone about it since. */
    WAITING,

    /** Since it was ended the phone has said or shown that it is still recording. */
    STILL_RECORDING,
    CONFIRMED,
}

/**
 * One SOS as the parents see it.
 *
 * @property startedAt null if only later messages have arrived so far. Treat it as a real SOS.
 * @property receivedAt when the relay received the first of it.
 * @property locations oldest first, by the child's clock.
 * @property latest the place that arrived last.
 * @property safeAt when the relay received the child's "I'm OK". This does not end the SOS.
 * @property safeSentAt when the child pressed it, on the child's clock.
 * @property seenBy parent device ids.
 * @property endedAt when a parent ended it, on that parent's clock. Practice may also end by itself.
 * @property endKnownAt when the relay received that, as nearly as this phone can tell.
 * @property recordingAt when the relay last received something which shows that the phone was recording it.
 * @property stoppedAt when the relay last received a status that does not name it.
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
    val latest: Sighting? = null,
    val safeSentAt: Long? = null,
    val endKnownAt: Long? = null,
    val recordingAt: Long? = null,
    val stoppedAt: Long? = null,
) {
    val isActive: Boolean get() = endedAt == null
    val latestLocation: Loc? get() = latest?.loc ?: locations.lastOrNull()

    /** The newest place is one the phone already knew when the child pressed the button. */
    val placeIsFromBefore: Boolean get() = latestLocation?.let { loc -> startedAt?.let { loc.at < it } } == true

    val stopping: Stopping
        get() {
            val ended = endKnownAt ?: endedAt ?: return Stopping.NOT_ASKED
            // What was already on its way when it was ended proves nothing.
            val recording = recordingAt?.takeIf { it > ended + ON_ITS_WAY_MILLIS }
            val stopped = stoppedAt?.takeIf { it > ended || endedBy == child }
            return when {
                stopped != null && stopped >= (recording ?: 0) -> Stopping.CONFIRMED
                recording != null -> Stopping.STILL_RECORDING
                else -> Stopping.WAITING
            }
        }

    override fun toString(): String = "Alert(active=$isActive, drill=$drill)"
}

/**
 * The relay had this SOS before this phone joined the family. The parents who were there then know about it, so this
 * phone shows it and says so, without the siren (PROTOCOL 4.1).
 */
fun FamilyInfo?.joinedAfter(alert: Alert): Boolean = this?.joinedAt?.let { alert.receivedAt < it } == true

/** SOS alerts on a parent phone, newest first. The foundation saves them as they arrive. */
interface AlertHistory {
    val alerts: StateFlow<List<Alert>>

    /** Something has come from a child that may be an SOS, and it cannot be read until this phone is unlocked. */
    val maybeWaiting: StateFlow<Boolean>

    /** Tells the other parent that someone is on it. */
    suspend fun markSeen(sosId: String)

    /** Ends the SOS, and every earlier one from the same child, on the child's phone and for both parents. */
    suspend fun end(sosId: String)

    /** Tells the child's phone once more to stop. For an SOS that has ended but is not [Stopping.CONFIRMED]. */
    suspend fun endAgain(sosId: String)

    /** Tells the parents again, in this phone's name, which recent SOSes have ended (PROTOCOL 4.1). */
    suspend fun shareEnds()
}

/**
 * The last things heard from a phone. Times are relay times, unless stated.
 *
 * @property checkInPressedAt when the child pressed "I'm OK", on the child's clock.
 */
@Serializable
data class PeerState(
    val lastHeardAt: Long,
    val status: PhoneStatus? = null,
    val statusAt: Long? = null,
    val location: Loc? = null,
    val checkInAt: Long? = null,
    val locationReceivedAt: Long? = null,
    val checkInPressedAt: Long? = null,
) {
    val sighting: Sighting? get() = location?.let { Sighting(it, locationReceivedAt ?: it.at) }

    override fun toString(): String = "PeerState"
}

interface PeerStates {
    /** By device id. */
    val states: StateFlow<Map<String, PeerState>>
}
