package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.AlertHistory
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.serialization.builtins.ListSerializer

/** Saves every SOS a parent phone hears about. Messages may arrive in any order. */
class AlertLog(
    stores: Stores,
    private val family: FamilyStore,
    private val clock: Clock,
    private val link: () -> Link,
) : AlertHistory {
    private val store = stores.open("history-alerts", StoreArea.PRIVATE, ListSerializer(Alert.serializer()), emptyList())
    override val alerts get() = store.value

    val handlers: Map<PayloadType, PayloadHandler> =
        PayloadType.entries.filter { it.isSos }.associateWith { PayloadHandler(::onSos) }

    override suspend fun markSeen(sosId: String) {
        val self = checkNotNull(family.identity.value) { "this phone is not paired" }.device
        link().send(Payload.SosSeen(sosId), Address.PARENTS)
        changeAny(sosId) { it.copy(seenBy = it.seenBy + self) }
    }

    override suspend fun end(sosId: String) {
        val self = checkNotNull(family.identity.value) { "this phone is not paired" }.device
        val end = Payload.SosEnd(sosId, clock.now())
        // The child's phone first: it is the one that has to stop.
        alerts.value.filter { it.sosId == sosId }.forEach { link().send(end, it.child) }
        link().send(end, Address.PARENTS)
        changeAny(sosId) { it.endedOnce(end.endedAt, self) }
    }

    private suspend fun onSos(incoming: Incoming) {
        if (family.identity.value?.role != Role.PARENT) return
        val from = incoming.from.id
        when (val payload = incoming.payload) {
            is Payload.SosStart -> changeFrom(incoming, payload.sosId) { alert ->
                val withStart = alert.copy(startedAt = payload.startedAt, drill = payload.drill)
                payload.loc?.let { withStart.withLocation(it) } ?: withStart
            }
            is Payload.SosLocation -> changeFrom(incoming, payload.sosId) { it.withLocation(payload.loc) }
            is Payload.SosSafe -> changeFrom(incoming, payload.sosId) { it.copy(safeAt = it.safeAt ?: incoming.receivedAt) }
            is Payload.SosSeen -> changeAny(payload.sosId) { it.copy(seenBy = it.seenBy + from) }
            is Payload.SosEnd -> changeAny(payload.sosId) { it.endedOnce(payload.endedAt, from) }
            else -> Unit
        }
    }

    /**
     * Changes the alert this child raised, creating it if this is the first we have heard. One child
     * cannot touch another's alert. If it cannot be saved it is still shown, which matters more.
     */
    private suspend fun changeFrom(incoming: Incoming, sosId: String, change: (Alert) -> Alert) {
        val child = incoming.from.id
        store.update { all ->
            val known = all.firstOrNull { it.sosId == sosId && it.child == child }
            if (known == null) {
                (listOf(change(Alert(sosId, child, receivedAt = incoming.receivedAt))) + all).keepRecent()
            } else {
                all.map { if (it === known) change(it) else it }
            }
        }
    }

    private suspend fun changeAny(sosId: String, change: (Alert) -> Alert) {
        store.update { all -> all.map { if (it.sosId == sosId) change(it) else it } }
    }

    private fun Alert.endedOnce(at: Long, by: String) = if (isActive) copy(endedAt = at, endedBy = by) else this

    private fun Alert.withLocation(loc: Loc): Alert {
        if (loc in locations) return this
        val sorted = (locations + loc).sortedBy { it.at }
        // Keep where it began and the recent path.
        return copy(locations = if (sorted.size <= MAX_LOCATIONS) sorted else sorted.take(1) + sorted.takeLast(MAX_LOCATIONS - 1))
    }

    /** Never forgets an SOS that is still going on. */
    private fun List<Alert>.keepRecent(): List<Alert> = filterIndexed { index, alert -> index < MAX_ALERTS || alert.isActive }

    private companion object {
        const val MAX_ALERTS = 50
        const val MAX_LOCATIONS = 2_000
    }
}
