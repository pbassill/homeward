package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.location.metresBetween
import kotlinx.coroutines.flow.filterNotNull

/** Sends where the child is, for as long as the SOS lasts. */
class TrackPart(private val link: Link, private val location: () -> LocationControl, private val clock: Clock) : SosPart {
    override suspend fun run(session: SosSession, working: () -> Unit) {
        val location = location()
        location.setSos(true)
        var sent: Loc? = null
        var sentAt: Long? = null
        location.last.filterNotNull().collect { loc ->
            val since = sentAt?.let { clock.elapsed() - it }
            val moved = sent?.let { metresBetween(it, loc) } ?: 0.0
            if (!TrackRules.isDue(since, moved, link.state.value == LinkState.Connected)) return@collect
            link.send(Payload.SosLocation(session.sosId, loc), Address.PARENTS)
            sent = loc
            sentAt = clock.elapsed()
            working()
        }
    }
}
