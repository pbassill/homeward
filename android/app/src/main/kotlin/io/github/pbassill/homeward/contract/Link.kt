package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.coroutines.flow.StateFlow

sealed interface LinkState {
    data object NotPaired : LinkState
    data object Connecting : LinkState
    data object Connected : LinkState

    /** Not connected, and trying again by itself. */
    data class Waiting(val reason: Reason) : LinkState

    enum class Reason {
        NO_CONNECTION,

        /** The relay answered but is not well, or is not our relay. */
        RELAY_ERROR,

        /** The relay does not accept this phone. It may have been removed from the family. */
        NOT_ACCEPTED,
    }
}

/**
 * @property id the envelope id, which receipts refer to.
 * @property saved false if the phone could not write it to storage. It is still being sent, but would
 * not survive a restart.
 */
data class Queued(val id: String, val saved: Boolean)

/** Talking to the rest of the family. Sealing, signing, retention and retries happen behind this. */
interface Link {
    val state: StateFlow<LinkState>

    /** When the relay was last heard from, in wall-clock time. Null if not since this process started. */
    val lastHeardAt: StateFlow<Long?>

    /** Milliseconds that this phone's clock is ahead of the relay's, as measured at the last log-in. */
    val clockAhead: StateFlow<Long>

    /**
     * Seals, saves and queues [payload], then returns without waiting for the network. SOS payloads go
     * ahead of everything else and are retried until the relay accepts them.
     *
     * [to] is `Address.ALL`, `PARENTS`, `CHILDREN` or a device id. Throws [IllegalStateException] if the
     * phone is not paired, if this role may not say this, or if the key is not available before unlock.
     * A child phone can always send.
     */
    suspend fun send(payload: Payload, to: String): Queued

    /** Waits until the relay has accepted the envelope. False if that does not happen in time. */
    suspend fun awaitAccepted(id: String, timeoutMillis: Long): Boolean

    /** Asks the relay for something that needs a session, for the health check. */
    suspend fun checkRoundTrip(): Boolean
}
