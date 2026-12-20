package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.Loc
import kotlinx.coroutines.flow.StateFlow

enum class LocationMode { IDLE, WATCHED, SOS }

/** Location on a child phone. Owned by `location/`. SOS beats watching, and watching beats idle. */
interface LocationControl {
    val mode: StateFlow<LocationMode>
    val last: StateFlow<Loc?>

    /** A parent's map is open until [until]. Each call renews the lease, up to the protocol's limit. */
    fun watchUntil(until: Long)

    /** Called by `sos/` only. */
    fun setSos(active: Boolean)
}
