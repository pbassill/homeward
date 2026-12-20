package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.location.metresBetween
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Sends where the child is, for as long as the SOS lasts. */
class TrackPart(private val link: Link, private val location: () -> LocationControl, private val clock: Clock) : SosPart {
    override suspend fun run(session: SosSession, working: () -> Unit) {
        val location = location()
        // Whatever is known already may be from long before. The first place after it must not wait.
        val old = location.last.value
        location.setSos(true)
        var sent: Loc? = null
        var sentAt: Long? = null
        while (true) {
            val loc = checkNotNull(location.last.first { it != null && it != sent })
            val since = sentAt?.takeIf { sent == null || sent != old }?.let { clock.elapsed() - it }
            val moved = sent?.let { metresBetween(it, loc) } ?: 0.0
            if (!TrackRules.isDue(since, moved, link.state.value == LinkState.Connected)) {
                // This one may be the last for a long time, so it is not forgotten. A newer one takes its place.
                delay(LOOK_AGAIN_MILLIS)
                continue
            }
            link.send(Payload.SosLocation(session.sosId, loc), Address.PARENTS)
            sent = loc
            sentAt = clock.elapsed()
            working()
        }
    }

    private companion object {
        const val LOOK_AGAIN_MILLIS = 250L
    }
}
