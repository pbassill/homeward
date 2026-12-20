package io.github.pbassill.homeward.contract

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * An SOS in progress on this child phone.
 *
 * @property startEnvelope the envelope id of `sos.start` once it is queued, so that a restart does not
 * send a second alert.
 * @property nextSeq the next segment number for each track, by wire name.
 */
@Serializable
data class ActiveSos(
    val sosId: String,
    val startedAt: Long,
    val drill: Boolean,
    val startEnvelope: String? = null,
    val nextSeq: Map<String, Int> = emptyMap(),
)

/**
 * Whether an SOS is active. Kept where it can be read before the first unlock, and written so that a
 * crash, a full disk or a damaged file cannot turn an active SOS into none.
 *
 * Calls are blocking and quick, so that `SosService` can make them at once.
 */
interface SosState {
    val active: StateFlow<ActiveSos?>

    /**
     * Only for the child's own action. It takes the place of an earlier one in a single step, so nobody ever sees
     * that there is none. Returns false if it could not be saved; it is active all the same.
     */
    fun begin(sos: ActiveSos): Boolean

    /** Changes details of the SOS in progress. Does nothing if [sosId] is not the active one. */
    fun update(sosId: String, change: (ActiveSos) -> ActiveSos): Boolean

    /** Only for a parent's `sos.end`, and for the end of practice. Returns false if [sosId] is not the active one. */
    fun end(sosId: String): Boolean
}
