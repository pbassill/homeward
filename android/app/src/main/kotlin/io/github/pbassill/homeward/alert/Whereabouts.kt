package io.github.pbassill.homeward.alert

import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.DISAGREE_MILLIS
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.Sighting

/** How far a place may be trusted to say where the child is. Help is sent by it, so nothing here is rounded up. */
enum class Freshness {
    /** Sent during this SOS, and within the last few minutes. */
    NOW,

    /** Sent during this SOS, but a while ago. */
    OLD,

    /** The phone already knew it when the child pressed the button. The child may have moved far since. */
    BEFORE,
}

/** The best place there is for an SOS. */
data class Whereabouts(val sighting: Sighting, val freshness: Freshness) {
    companion object {
        /** A place comes at least once a minute while all is well. */
        const val NOW_MILLIS = 2 * 60_000L

        /**
         * @param state what else is known of the phone. It may know a newer place than the one that the SOS began with.
         * @param relayNow the time by the relay's clock, because the child's may be wrong.
         */
        fun of(alert: Alert, state: PeerState?, relayNow: Long): Whereabouts? {
            val sent = alert.latest ?: alert.latestLocation?.let { Sighting(it, it.at) }
            val began = alert.startedAt ?: (alert.receivedAt - DISAGREE_MILLIS)
            val during = sent?.takeIf { it.loc.at >= began }
            if (during != null) {
                val fresh = relayNow - during.receivedAt <= NOW_MILLIS && during.receivedAt - during.loc.at <= NOW_MILLIS
                return Whereabouts(during, if (fresh) Freshness.NOW else Freshness.OLD)
            }
            val known = listOfNotNull(sent, state?.sighting).maxByOrNull { it.loc.at } ?: return null
            return Whereabouts(known, Freshness.BEFORE)
        }
    }
}
