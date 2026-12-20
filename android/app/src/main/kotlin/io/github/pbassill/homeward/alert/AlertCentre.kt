package io.github.pbassill.homeward.alert

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

/** Names one child's SOS. A second child using the same id must not count as already seen. */
val Alert.key: String get() = "$sosId:$child"

/** What [AlertCentre] does to the phone. Each may fail without stopping the others. */
interface AlertOutput {
    /** @param insistent the siren is not playing, so the notification must make the noise by itself. */
    fun show(alert: Alert, acknowledged: Boolean, insistent: Boolean)

    fun isShowing(key: String): Boolean

    /** The SOS is over. [byThisPhone] needs no announcement. */
    fun ended(alert: Alert, byThisPhone: Boolean, quietly: Boolean)

    /** Brings up the alert screen if Android lets us. Otherwise the notification does it. */
    fun openScreen()

    /** Keeps the processor running for a little longer than one check. */
    fun stayAwake()
}

/**
 * Sounds the siren for every SOS until somebody presses the button on this phone. It knows nothing about
 * maps, recordings or what3words, so no fault in those can keep it quiet.
 *
 * Everything is worked out again from the saved alerts at each step, so a restart, a message that
 * arrives twice or in the wrong order, or a notification that was swiped away all come right.
 */
class AlertCentre(private val graph: Graph, private val siren: Siren, private val output: AlertOutput) {
    private val acknowledged = graph.stores.open("alert-seen", StoreArea.DEVICE, SetSerializer(String.serializer()), emptySet())

    /** Alerts that arrived but are not in the history, perhaps because it could not be written. */
    private val unsaved = MutableStateFlow(emptyMap<String, Alert>())
    private val testing = MutableStateFlow(false)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val stepping = Mutex()

    private val heldBack = HashMap<String, Long>()
    private val opened = HashSet<String>()
    private val told = HashSet<String>()
    private val tellAfter = HashMap<String, Long>()
    private var sounding = false

    /** Every alert, newest first, including any that could not be saved. */
    val alerts: StateFlow<List<Alert>> =
        combine(graph.alerts.alerts, unsaved) { _, _ -> allAlerts() }.stateIn(graph.scope, SharingStarted.Eagerly, allAlerts())

    /** Keys of alerts that this phone has acknowledged. */
    val seen: StateFlow<Set<String>> get() = acknowledged.value

    fun isAcknowledged(alert: Alert): Boolean = alert.key in seen.value || graph.family.info.value?.self?.id in alert.seenBy

    fun start() {
        graph.scope.launch {
            combine(graph.alerts.alerts, unsaved, acknowledged.value, graph.family.info, testing) { _, _, _, _, _ -> }
                .collect { wake.trySend(Unit) }
        }
        graph.scope.launch {
            while (true) {
                val busy = attempt("check the alerts") { step() } ?: true
                if (busy) withTimeoutOrNull(CHECK_MILLIS) { wake.receive() } else wake.receive()
            }
        }
    }

    /** Returns once the alarm has been raised, so that a message is offered again if this phone stops first. */
    suspend fun onSos(incoming: Incoming) {
        if (graph.family.info.value?.self?.role != Role.PARENT) return
        val sosId = when (val payload = incoming.payload) {
            is Payload.SosStart -> payload.sosId
            is Payload.SosLocation -> payload.sosId
            is Payload.SosSafe -> payload.sosId
            else -> null
        }
        if (sosId != null && graph.alerts.alerts.value.none { it.sosId == sosId && it.child == incoming.from.id }) {
            remember(incoming, sosId)
        }
        (incoming.payload as? Payload.SosEnd)?.let { end ->
            unsaved.update { all ->
                all.mapValues { (_, alert) ->
                    if (alert.sosId == end.sosId && alert.isActive) alert.copy(endedAt = end.endedAt, endedBy = incoming.from.id) else alert
                }
            }
        }
        step()
        wake.trySend(Unit)
    }

    /** Stops the siren on this phone at once, then tells the other parent. Never throws. */
    suspend fun acknowledge(alert: Alert) {
        // The value changes even if the disk is full, and this area needs no unlock.
        if (!acknowledged.update { it + alert.key }) Logs.warn("an acknowledgement was not saved")
        step()
        wake.trySend(Unit)
    }

    /** Ends the SOS for everyone. False if the message could not even be queued: then nothing has changed. */
    suspend fun end(alert: Alert): Boolean {
        try {
            if (graph.alerts.alerts.value.any { it.key == alert.key }) {
                graph.alerts.end(alert.sosId)
            } else {
                val end = Payload.SosEnd(alert.sosId, graph.clock.now())
                graph.link.send(end, alert.child)
                graph.link.send(end, Address.PARENTS)
                unsaved.update { it + (alert.key to alert.copy(endedAt = end.endedAt, endedBy = graph.family.info.value?.self?.id)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Logs.warn("the SOS could not be ended", e)
            return false
        }
        step()
        return true
    }

    /** Plays the siren for a moment, for the health check. Returns whether it started. */
    suspend fun testSiren(millis: Long): Boolean {
        testing.value = true
        try {
            step()
            val started = sounding
            delay(millis)
            return started
        } finally {
            testing.value = false
            wake.trySend(Unit)
        }
    }

    /** Puts the phone in the state that the alerts call for. Returns true while there is something to watch. */
    private suspend fun step(): Boolean = stepping.withLock {
        val self = graph.family.info.value?.self
        val all = if (self?.role == Role.PARENT) allAlerts() else emptyList()
        val active = all.filter { it.isActive }
        val waiting = active.filter { !isAcknowledged(it) && isHeldBack(it) }
        val ringing = active.filter { !isAcknowledged(it) } - waiting.toSet()

        if (ringing.isNotEmpty()) attempt("stay awake") { output.stayAwake() }
        sounding = if (ringing.isNotEmpty() || testing.value) {
            attempt("sound the siren") { siren.start() } == true
        } else {
            attempt("stop the siren") { siren.stop() }
            false
        }
        for (alert in active - waiting.toSet()) {
            attempt("show the alert") { output.show(alert, isAcknowledged(alert), insistent = !sounding) }
        }
        if (ringing.any { opened.add(it.key) }) attempt("open the alert screen") { output.openScreen() }
        all.filter { !it.isActive }.forEach { finish(it, self?.id) }
        val untold = active.filter { it.key in seen.value && !tellOthers(it, self?.id) }
        ringing.isNotEmpty() || waiting.isNotEmpty() || untold.isNotEmpty()
    }

    private suspend fun finish(alert: Alert, self: String?) {
        if (isAcknowledged(alert) && attempt("look at the notices") { output.isShowing(alert.key) } != true) return
        val old = graph.clock.now() - alert.receivedAt > OLD_MILLIS
        attempt("say that the alert is over") { output.ended(alert, alert.endedBy == self, quietly = old) }
        acknowledged.update { it + alert.key }
    }

    /** True once the other parent has been told, or will be by the outbox. */
    private suspend fun tellOthers(alert: Alert, self: String?): Boolean {
        if (self in alert.seenBy || alert.key in told) return true
        val now = graph.clock.elapsed()
        if (now < (tellAfter[alert.key] ?: 0)) return false
        tellAfter[alert.key] = now + TELL_AGAIN_MILLIS
        val sent = attempt("tell the other parent") { graph.alerts.markSeen(alert.sosId) } != null
        if (sent) told += alert.key
        return sent
    }

    /**
     * After being off, a phone receives an old SOS and the message that ended it one after the other. An
     * old one is given a moment for the rest to arrive. A new one never waits.
     */
    private fun isHeldBack(alert: Alert): Boolean {
        if (graph.clock.now() - alert.receivedAt < OLD_MILLIS) return false
        val since = heldBack.getOrPut(alert.key) { graph.clock.elapsed() }
        return graph.clock.elapsed() - since < SETTLE_MILLIS
    }

    private fun allAlerts(): List<Alert> {
        val saved = graph.alerts.alerts.value
        val known = saved.mapTo(HashSet()) { it.key }
        return unsaved.value.values.filter { it.key !in known } + saved
    }

    private fun remember(incoming: Incoming, sosId: String) {
        val start = incoming.payload as? Payload.SosStart
        val loc = start?.loc ?: (incoming.payload as? Payload.SosLocation)?.loc
        unsaved.update { all ->
            val fresh = Alert(sosId, incoming.from.id, receivedAt = incoming.receivedAt)
            val before = all[fresh.key] ?: fresh
            all + (fresh.key to before.copy(
                startedAt = start?.startedAt ?: before.startedAt,
                drill = start?.drill ?: before.drill,
                locations = before.locations + listOfNotNull(loc),
                safeAt = before.safeAt ?: incoming.receivedAt.takeIf { incoming.payload is Payload.SosSafe },
            ))
        }
    }

    /** Null if it failed. Nothing here may stop the rest of the alarm. */
    private inline fun <T> attempt(what: String, act: () -> T): T? = try {
        act()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logs.warn("could not $what", e)
        null
    } catch (e: LinkageError) {
        Logs.warn("could not $what", e)
        null
    }

    companion object {
        const val CHECK_MILLIS = 5_000L
        const val SETTLE_MILLIS = 5_000L
        const val OLD_MILLIS = 10 * 60_000L
        private const val TELL_AGAIN_MILLIS = 5_000L
    }
}
