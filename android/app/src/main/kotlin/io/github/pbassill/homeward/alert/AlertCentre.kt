package io.github.pbassill.homeward.alert

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Sighting
import io.github.pbassill.homeward.contract.Stopping
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.joinedAfter
import io.github.pbassill.homeward.contract.relayNow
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

enum class SirenTest { PLAYED, FAILED, MUTED }

/** What [AlertCentre] does to the phone. Each may fail without stopping the others. */
interface AlertOutput {
    /** @param insistent the siren is not playing, so the notification must make the noise by itself. */
    fun show(alert: Alert, acknowledged: Boolean, insistent: Boolean)

    fun isShowing(key: String): Boolean

    /** There may be an SOS, but this phone must be unlocked before it can tell. */
    fun showSealed(insistent: Boolean)

    fun hideSealed()

    /** The SOS is over. [byThisPhone] needs no announcement. */
    fun ended(alert: Alert, byThisPhone: Boolean, quietly: Boolean)

    /** Brings up the alert screen if Android lets us. Otherwise the notification does it. */
    fun openScreen()

    /** Keeps the processor running for a little longer than one check. */
    fun stayAwake()

    /** Do Not Disturb is on in some form, so the siren may be playing without anybody hearing it. */
    fun sirenMayBeMuted(): Boolean

    /** Do Not Disturb mutes alarms, so the siren cannot be heard now. */
    fun sirenIsMuted(): Boolean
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
    private val endedAgain = HashMap<String, EndedAgain>()
    private var sounding = false

    /** Every alert, newest first, including any that could not be saved. */
    val alerts: StateFlow<List<Alert>> =
        combine(graph.alerts.alerts, unsaved) { _, _ -> allAlerts() }.stateIn(graph.scope, SharingStarted.Eagerly, allAlerts())

    /** Keys of alerts that this phone has acknowledged. */
    val seen: StateFlow<Set<String>> get() = acknowledged.value

    fun isAcknowledged(alert: Alert): Boolean = alert.key in seen.value || graph.family.info.value?.self?.id in alert.seenBy

    /** Nobody has to do anything here for this phone to stay quiet about it. */
    fun needsNobody(alert: Alert): Boolean = isAcknowledged(alert) || graph.family.info.value.joinedAfter(alert)

    fun start() {
        graph.scope.launch {
            combine(graph.alerts.alerts, unsaved, acknowledged.value, graph.family.info, testing) { _, _, _, _, _ -> }
                .collect { wake.trySend(Unit) }
        }
        graph.scope.launch { graph.alerts.maybeWaiting.collect { wake.trySend(Unit) } }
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
                    if (alert.sosId == end.sosId && alert.isActive) {
                        alert.copy(endedAt = end.endedAt, endedBy = incoming.from.id, endKnownAt = incoming.receivedAt)
                    } else {
                        alert
                    }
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
            if (graph.alerts.alerts.value.any { it.key == alert.key }) graph.alerts.end(alert.sosId)
            val saved = graph.alerts.alerts.value.mapTo(HashSet()) { it.key }
            unsaved.value.values
                .filter { it.child == alert.child && it.isActive && it.receivedAt <= alert.receivedAt && it.key !in saved }
                .forEach { endUnsaved(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            Logs.warn("the SOS could not be ended", e)
            return false
        }
        step()
        return true
    }

    private suspend fun endUnsaved(alert: Alert) {
        val end = Payload.SosEnd(alert.sosId, graph.clock.now())
        graph.link.send(end, Address.PARENTS)
        graph.link.send(end, alert.child)
        val ended = alert.copy(endedAt = end.endedAt, endedBy = graph.family.info.value?.self?.id, endKnownAt = graph.relayNow())
        unsaved.update { it + (alert.key to ended) }
    }

    /** Asks the child's phone once more to stop, because a parent pressed the button. False if it could not be queued. */
    suspend fun endAgain(alert: Alert): Boolean = attempt("end the SOS again") { graph.alerts.endAgain(alert.sosId) } != null

    /** Plays the siren for a moment, for the health check. */
    suspend fun testSiren(millis: Long): SirenTest {
        testing.value = true
        try {
            step()
            val result = when {
                !sounding -> SirenTest.FAILED
                // Android says that it is playing, whether or not it lets it be heard.
                attempt("look at Do Not Disturb") { output.sirenIsMuted() } == true -> SirenTest.MUTED
                else -> SirenTest.PLAYED
            }
            delay(millis)
            return result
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
        val unseen = active.filter { !needsNobody(it) }
        val waiting = unseen.filter { isHeldBack(it) }
        val ringing = unseen - waiting.toSet()

        val sealed = self?.role == Role.PARENT && graph.alerts.maybeWaiting.value

        if (ringing.isNotEmpty() || sealed) attempt("stay awake") { output.stayAwake() }
        sounding = if (ringing.isNotEmpty() || sealed || testing.value) {
            attempt("sound the siren") { siren.start() } == true
        } else {
            attempt("stop the siren") { siren.stop() }
            false
        }
        val insistent = !sounding || attempt("look at Do Not Disturb") { output.sirenMayBeMuted() } != false
        for (alert in active - waiting.toSet()) {
            attempt("show the alert") { output.show(alert, needsNobody(alert), insistent) }
        }
        if (sealed) {
            attempt("say that it must be unlocked") { output.showSealed(insistent) }
        } else {
            attempt("hide that notice") { output.hideSealed() }
        }
        if (ringing.any { opened.add(it.key) }) attempt("open the alert screen") { output.openScreen() }
        all.filter { !it.isActive }.forEach { finish(it, self?.id) }
        val untold = active.filter { it.key in seen.value && !tellOthers(it, self?.id) }
        val unstopped = all.filter { !stopAgain(it) }
        ringing.isNotEmpty() || sealed || waiting.isNotEmpty() || untold.isNotEmpty() || unstopped.isNotEmpty()
    }

    private class EndedAgain(val because: Long, val at: Long, val wait: Long, val inSilence: Boolean)

    /**
     * Asks the child's phone to stop once more if a parent has ended the SOS and it goes on recording, or says
     * nothing. The end may have run out, or gone with the phone of the parent who sent it, and an answer can be lost
     * or come too early to count. At most once a minute and then less often. Returns false if there is more to do.
     */
    private suspend fun stopAgain(alert: Alert): Boolean {
        val sign = alert.recordingAt ?: 0
        val last = endedAgain[alert.key]
        when (alert.stopping) {
            Stopping.NOT_ASKED, Stopping.CONFIRMED -> return true
            // One for each new sign of recording.
            Stopping.STILL_RECORDING -> if (last != null && sign <= last.because) return true
            Stopping.WAITING -> {
                if (graph.family.info.value?.children.orEmpty().none { it.id == alert.child }) return true
                val waited = graph.relayNow() - (alert.endKnownAt ?: return true)
                // By then a phone that is on has sent its status anyway, and one that is off gets the first end.
                if (waited > UNANSWERED_MILLIS) return true
                if (waited < ANSWER_MILLIS) return false
            }
        }
        val now = graph.clock.elapsed()
        val silent = alert.stopping == Stopping.WAITING
        // A phone that is heard again after a silence is likely to answer, so the long waits are over.
        val afresh = last == null || (last.inSilence && !silent)
        if (last != null && now - last.at < (if (afresh) END_AGAIN_MILLIS else last.wait)) return false
        if (attempt("end the SOS again") { graph.alerts.endAgain(alert.sosId) } == null) return false
        val wait = if (last == null || afresh) END_AGAIN_MILLIS else minOf(last.wait * 2, END_AGAIN_LONGEST_MILLIS)
        endedAgain[alert.key] = EndedAgain(sign, now, wait, silent)
        // A sign of recording wakes this up. Silence does not.
        return !silent
    }

    private suspend fun finish(alert: Alert, self: String?) {
        if (isAcknowledged(alert) && attempt("look at the notices") { output.isShowing(alert.key) } != true) return
        val old = graph.relayNow() - alert.receivedAt > OLD_MILLIS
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
        if (graph.relayNow() - alert.receivedAt < OLD_MILLIS) return false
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
        val during = (incoming.payload as? Payload.SosLocation)?.loc
        val loc = start?.loc ?: during
        unsaved.update { all ->
            val fresh = Alert(sosId, incoming.from.id, receivedAt = incoming.receivedAt)
            val before = all[fresh.key] ?: fresh
            all + (fresh.key to before.copy(
                startedAt = start?.startedAt ?: before.startedAt,
                drill = start?.drill ?: before.drill,
                locations = before.locations + listOfNotNull(loc),
                latest = loc?.takeIf { during != null || before.latest == null }?.let { Sighting(it, incoming.receivedAt) } ?: before.latest,
                safeAt = before.safeAt ?: incoming.receivedAt.takeIf { incoming.payload is Payload.SosSafe },
                safeSentAt = before.safeSentAt ?: incoming.sentAt.takeIf { incoming.payload is Payload.SosSafe },
                recordingAt = if (during != null) incoming.receivedAt else before.recordingAt,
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

        /** How long the child's phone has to say that it has stopped, and how long it is asked. */
        private const val ANSWER_MILLIS = 20_000L
        private const val UNANSWERED_MILLIS = 30 * 60_000L

        /** PROTOCOL 6: at most once a minute. */
        const val END_AGAIN_MILLIS = 60_000L
        private const val END_AGAIN_LONGEST_MILLIS = 15 * 60_000L
    }
}
