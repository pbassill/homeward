package io.github.pbassill.homeward.parent.place

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.core.protocol.Payload
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Asks children's phones for frequent positions for as long as [keep] runs, which is while a map is on
 * screen. Nothing tells them to stop: the lease runs out, so a crash here cannot leave a phone tracking.
 */
class WatchLease(private val link: Link, private val clock: Clock) {
    suspend fun keep(children: List<String>): Nothing {
        while (true) {
            // The request is only about now, so there is no use in queueing it while offline.
            link.state.first { it == LinkState.Connected }
            children.forEach { ask(it) }
            delay(RENEW_MILLIS)
        }
    }

    private suspend fun ask(child: String) {
        try {
            link.send(Payload.Watch(clock.now() + LEASE_MILLIS), child)
        } catch (e: IllegalStateException) {
            Logs.warn("could not ask a phone for its position", e)
        }
    }

    companion object {
        const val LEASE_MILLIS = 2 * 60_000L
        const val RENEW_MILLIS = 45_000L
    }
}
