package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.AlertHistory
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Sighting
import io.github.pbassill.homeward.contract.Stopping
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.flow.MutableStateFlow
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
    override val maybeWaiting = MutableStateFlow(false)

    val handlers: Map<PayloadType, PayloadHandler> =
        (PayloadType.entries.filter { it.isSos } + PayloadType.STATUS).associateWith { PayloadHandler(::onSos) }

    override suspend fun markSeen(sosId: String) {
        val self = checkNotNull(family.identity.value) { "this phone is not paired" }.device
        link().send(Payload.SosSeen(sosId), Address.PARENTS)
        changeAny(sosId) { it.copy(seenBy = it.seenBy + self) }
    }

    override suspend fun end(sosId: String) {
        val self = checkNotNull(family.identity.value) { "this phone is not paired" }.device
        val now = clock.now()
        val known = alerts.value
        val wanted = known.filter { it.sosId == sosId }
        // A child who pressed several times is one child who needs help, and one end is enough for all of it.
        val earlier = known.filter { old ->
            old.isActive && old.sosId != sosId && wanted.any { it.child == old.child && it.receivedAt >= old.receivedAt }
        }
        val ids = listOf(sosId) + earlier.map { it.sosId }
        // The parents' copies first: what the child's phone answers counts only if the relay gets it after them.
        ids.forEach { link().send(Payload.SosEnd(it, now), Address.PARENTS) }
        (wanted + earlier).forEach { link().send(Payload.SosEnd(it.sosId, now), it.child) }
        for (id in ids) changeAny(id) { it.endedOnce(now, self, knownAt = now - link().clockAhead.value) }
    }

    override suspend fun endAgain(sosId: String) {
        for (alert in alerts.value.filter { it.sosId == sosId }) {
            link().send(Payload.SosEnd(sosId, alert.endedAt ?: continue), alert.child)
        }
    }

    override suspend fun shareEnds() {
        val since = clock.now() - link().clockAhead.value - SHARE_MILLIS
        for (alert in alerts.value.filter { it.receivedAt >= since }) {
            link().send(Payload.SosEnd(alert.sosId, alert.endedAt ?: continue), Address.PARENTS)
        }
    }

    private suspend fun onSos(incoming: Incoming) {
        if (family.identity.value?.role != Role.PARENT) return
        val from = incoming.from.id
        when (val payload = incoming.payload) {
            is Payload.SosStart -> changeFrom(incoming, payload.sosId) { alert ->
                val withStart = alert.copy(startedAt = payload.startedAt, drill = payload.drill)
                // This is the place from before, so a place sent during the SOS is never replaced by it.
                payload.loc?.let { withStart.withLocation(it, incoming, inOrder = false) } ?: withStart
            }
            is Payload.SosLocation -> changeFrom(incoming, payload.sosId) {
                it.withLocation(payload.loc, incoming, inOrder = true).copy(recordingAt = maxOf(it.recordingAt ?: 0, incoming.receivedAt))
            }
            is Payload.SosSafe -> changeFrom(incoming, payload.sosId) {
                if (it.safeAt == null) it.copy(safeAt = incoming.receivedAt, safeSentAt = incoming.sentAt) else it
            }
            is Payload.SosSeen -> changeAny(payload.sosId) { it.copy(seenBy = it.seenBy + from) }
            is Payload.SosEnd -> changeAny(payload.sosId) { it.endedOnce(payload.endedAt, from, incoming.receivedAt) }
            is Payload.Status -> onStatus(payload.status, from, incoming.receivedAt)
            else -> Unit
        }
    }

    /** The child's phone says which SOS it is recording, if any. That never ends a real one. Practice ends itself. */
    private suspend fun onStatus(status: PhoneStatus, child: String, at: Long) {
        fun Alert.isOpen() = this.child == child && if (isActive) drill else stopping != Stopping.CONFIRMED
        if (alerts.value.none { it.isOpen() }) return
        store.update { all ->
            all.map { alert ->
                when {
                    !alert.isOpen() -> alert
                    status.sos?.sosId == alert.sosId -> alert.copy(recordingAt = maxOf(alert.recordingAt ?: 0, at))
                    !alert.isActive -> alert.copy(stoppedAt = maxOf(alert.stoppedAt ?: 0, at))
                    // Written before the practice began, so it says nothing about it.
                    status.at < (alert.startedAt ?: 0) -> alert
                    else -> alert.endedOnce(at, child, at).copy(stoppedAt = at)
                }
            }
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

    private fun Alert.endedOnce(at: Long, by: String, knownAt: Long) =
        if (isActive) copy(endedAt = at, endedBy = by, endKnownAt = knownAt) else this

    private fun Alert.withLocation(loc: Loc, incoming: Incoming, inOrder: Boolean): Alert {
        val placed = copy(latest = LatestPlace.of(latest, Sighting(loc, incoming.receivedAt), inOrder))
        if (loc in locations) return placed
        val sorted = (locations + loc).sortedBy { it.at }
        // Keep where it began and the recent path.
        return placed.copy(locations = if (sorted.size <= MAX_LOCATIONS) sorted else sorted.take(1) + sorted.takeLast(MAX_LOCATIONS - 1))
    }

    /** Never forgets an SOS that is still going on. */
    private fun List<Alert>.keepRecent(): List<Alert> = filterIndexed { index, alert -> index < MAX_ALERTS || alert.isActive }

    private companion object {
        const val MAX_ALERTS = 50
        const val MAX_LOCATIONS = 2_000

        /** PROTOCOL 4.1. */
        const val SHARE_MILLIS = 30L * 24 * 60 * 60_000
    }
}
