package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.PeerStates
import io.github.pbassill.homeward.contract.Sighting
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** Remembers the last thing each phone said about itself. */
class PeerStateLog(stores: Stores) : PeerStates {
    private val store = stores.open(
        "history-phones", StoreArea.PRIVATE, MapSerializer(String.serializer(), PeerState.serializer()), emptyMap(),
    )
    override val states get() = store.value

    val handlers: Map<PayloadType, PayloadHandler> = PayloadType.entries.associateWith { PayloadHandler(::onAny) }

    private suspend fun onAny(incoming: Incoming) {
        store.update { all ->
            val before = all[incoming.from.id] ?: PeerState(incoming.receivedAt)
            val heard = before.copy(lastHeardAt = maxOf(before.lastHeardAt, incoming.receivedAt))
            val after = when (val payload = incoming.payload) {
                is Payload.Status ->
                    if (incoming.receivedAt >= (before.statusAt ?: 0)) heard.copy(status = payload.status, statusAt = incoming.receivedAt) else heard
                is Payload.CheckIn ->
                    if (incoming.receivedAt >= (before.checkInAt ?: 0)) {
                        heard.copy(checkInAt = incoming.receivedAt, checkInPressedAt = payload.at)
                    } else {
                        heard
                    }
                is Payload.Location -> heard.at(payload.loc, incoming)
                is Payload.LocationTrack -> heard.at(payload.loc, incoming)
                is Payload.SosLocation -> heard.at(payload.loc, incoming)
                is Payload.SosStart -> payload.loc?.let { heard.at(it, incoming) } ?: heard
                else -> heard
            }
            all + (incoming.from.id to after)
        }
    }

    private fun PeerState.at(loc: Loc, incoming: Incoming): PeerState {
        val now = LatestPlace.of(sighting, Sighting(loc, incoming.receivedAt), inOrder = false)
        return copy(location = now.loc, locationReceivedAt = now.receivedAt)
    }
}
