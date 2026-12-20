package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Carries out what [SosMachine] decides. It lives as long as the process, not the service, so an SOS
 * still goes out if Android refuses the service.
 */
class SosEngine(
    private val scope: CoroutineScope,
    private val state: SosState,
    private val clock: Clock,
    private val location: () -> LocationControl,
    private val phone: SosPhone,
    private val problems: Problems,
    private val parts: Map<Part, SosPart>,
) {
    private class Asked(val event: SosEvent, val done: CompletableDeferred<Unit> = CompletableDeferred())

    private val events = Channel<Asked>(Channel.UNLIMITED)
    private val jobs = ConcurrentHashMap<Part, Job>()
    private val serviceNeeded = MutableStateFlow(false)
    private val foreground = MutableStateFlow(0)
    private val holds = MutableStateFlow(0)

    /** How many holds of the button have reached this, so that `SosActivity` can tell that its own has. */
    val holdsHeard = holds.asStateFlow()

    /** `SosService` stops itself when this turns false. */
    val needsService = serviceNeeded.asStateFlow()

    /** The foreground types that Android has allowed `SosService`, or 0 if it is not in the foreground. */
    val foregroundTypes = foreground.asStateFlow()

    private var model: SosModel = SosModel.Idle
    private var session: SosSession? = null

    init {
        scope.launch { for (asked in events) deal(asked) }
        scope.launch {
            var last: String? = null
            state.active.collect { sos ->
                if (sos == null) last?.let { post(SosEvent.Forgotten(it)) }
                last = sos?.sosId
            }
        }
    }

    /** Only for the child's own hold of the button, through `SosActivity`. */
    fun begin(drill: Boolean) {
        serviceNeeded.value = true
        post(SosEvent.Held(SosRef(Ids.random(), clock.now(), drill), clock.elapsed()))
        holds.update { it + 1 }
    }

    /** Ends practice from this phone. It does nothing to a real SOS, which only a parent may end. */
    fun stopPractice() {
        state.active.value?.takeIf { it.drill }?.let { post(SosEvent.PracticeOver(it.sosId)) }
    }

    /** Goes on with a saved SOS. Does nothing if there is none, or if it is already going on. */
    fun resume() {
        val saved = state.active.value ?: return
        serviceNeeded.value = true
        post(SosEvent.Resumed(saved.ref()))
    }

    /** Returns once it has been dealt with. Does nothing unless [byParent] and [sosId] is the SOS in progress. */
    suspend fun askToEnd(sosId: String, byParent: Boolean) = post(SosEvent.EndAsked(sosId, byParent)).join()

    fun onForeground(types: Int) {
        foreground.value = types
    }

    private fun post(event: SosEvent): Job = Asked(event).also { events.trySend(it) }.done

    private suspend fun deal(asked: Asked) {
        try {
            if (asked.event is SosEvent.Held || asked.event is SosEvent.EndAsked) catchUp()
            take(asked.event)
        } catch (e: RuntimeException) {
            currentCoroutineContext().ensureActive()
            Logs.warn("could not deal with an SOS event", e)
        } finally {
            asked.done.complete(Unit)
        }
    }

    /** A saved SOS that has not been resumed yet comes first, so that it is not begun twice or left behind. */
    private suspend fun catchUp() {
        val saved = state.active.value
        if (model == SosModel.Idle && saved != null) take(SosEvent.Resumed(saved.ref()))
    }

    private suspend fun take(event: SosEvent) {
        val step = SosMachine.next(model, event)
        model = step.model
        step.effects.forEach { perform(it) }
        if (model is SosModel.Active) serviceNeeded.value = true
    }

    /** One step that fails or hangs does not keep the next from being done. */
    private suspend fun perform(effect: SosEffect) {
        val job = scope.launch { isolated("an SOS step failed") { carryOut(effect) } }
        if (withTimeoutOrNull(PATIENCE_MILLIS) { job.join() } == null) Logs.warn("an SOS step is slow; going on without it")
    }

    private suspend fun carryOut(effect: SosEffect) {
        when (effect) {
            is SosEffect.Save -> save(effect.sos)
            is SosEffect.Forget -> state.end(effect.sosId)
            SosEffect.StayAwake -> phone.stayAwake()
            is SosEffect.Start -> start(effect)
            is SosEffect.Stop -> jobs.remove(effect.part)?.cancelAndJoin()
            SosEffect.DisplayOff -> phone.displayOff()
            SosEffect.WatchStrain -> phone.watchStrain { post(SosEvent.Strained(it)) }
            is SosEffect.LimitPractice -> limitPractice(effect.sosId)
            is SosEffect.Report -> problemFor(effect.part)?.let { problems.set(it, effect.failing) }
            SosEffect.Release -> release()
        }
    }

    private fun save(sos: SosRef) {
        if (!state.begin(ActiveSos(sos.sosId, sos.startedAt, sos.drill))) Logs.warn("the SOS is active but could not be saved")
    }

    /** Looks at the clock as well: a wait stands still while the phone sleeps, and recording might not. */
    private fun limitPractice(sosId: String) {
        val began = clock.elapsed()
        scope.launch {
            repeat((SosMachine.PRACTICE_MILLIS / PRACTICE_LOOK_MILLIS).toInt()) {
                if (clock.elapsed() - began < SosMachine.PRACTICE_MILLIS) delay(PRACTICE_LOOK_MILLIS)
            }
            post(SosEvent.PracticeOver(sosId))
        }
    }

    private suspend fun start(effect: SosEffect.Start) {
        val part = parts[effect.part] ?: return
        val session = sessionFor(effect.sos)
        val heardFrom = CompletableDeferred<Unit>()
        val before = jobs[effect.part]
        before?.cancel()
        jobs[effect.part] = scope.launch {
            // Two of the same would fight over the camera or the microphone.
            withTimeoutOrNull(PATIENCE_MILLIS) { before?.join() }
            delay(effect.afterMillis)
            run(part, effect.part, session, heardFrom)
        }
        // The alert goes first, but if it cannot even be queued, nothing else waits for it.
        if (effect.part == Part.ALERT && effect.afterMillis == 0L) withTimeoutOrNull(HEAD_START_MILLIS) { heardFrom.join() }
    }

    private suspend fun run(part: SosPart, which: Part, session: SosSession, heardFrom: CompletableDeferred<Unit>) {
        isolated("part $which of an SOS failed") {
            part.run(session) {
                heardFrom.complete(Unit)
                post(SosEvent.Working(session.sosId, which))
            }
        }
        heardFrom.complete(Unit)
        post(SosEvent.Failed(session.sosId, which))
    }

    private fun sessionFor(sos: SosRef): SosSession = synchronized(this) {
        val heldAt = (model as? SosModel.Active)?.heldAt
        session?.takeIf { it.sosId == sos.sosId } ?: SosSession(sos, resumed = heldAt == null).also { session = it }
    }

    private fun release() {
        isolatedNow { location().setSos(false) }
        isolatedNow { phone.release() }
        Part.entries.mapNotNull(::problemFor).forEach { problems.set(it, false) }
        problems.set(StatusProblem.SOS_NOT_RECEIVED_BY_RELAY, false)
        session = null
        serviceNeeded.value = false
    }

    private fun isolatedNow(step: () -> Unit) = try {
        step()
    } catch (e: RuntimeException) {
        Logs.warn("could not tidy up after an SOS", e)
    }

    /** Errors are caught as well as exceptions: a video that runs out of memory must not end the alert. */
    private suspend fun isolated(failure: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Logs.warn(failure, e)
        } catch (e: Throwable) {
            Logs.warn(failure, e)
        }
    }

    private fun problemFor(part: Part): StatusProblem? = when (part) {
        Part.AUDIO -> StatusProblem.SOS_AUDIO_FAILED
        Part.VIDEO -> StatusProblem.SOS_VIDEO_FAILED
        Part.TEXT -> StatusProblem.SOS_SMS_FAILED
        Part.SERVICE, Part.ALERT, Part.LOCATION -> null
    }

    private fun ActiveSos.ref() = SosRef(sosId, startedAt, drill)

    private companion object {
        const val PATIENCE_MILLIS = 3_000L
        const val HEAD_START_MILLIS = 2_000L
        const val PRACTICE_LOOK_MILLIS = 1_000L
    }
}
