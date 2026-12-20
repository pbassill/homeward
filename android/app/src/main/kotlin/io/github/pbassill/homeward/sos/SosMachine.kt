package io.github.pbassill.homeward.sos

/** The parts of an SOS. Each runs by itself: any one may fail without stopping the others. */
enum class Part(val longestWaitMillis: Long) {
    /** Being a foreground service, so that Android leaves the rest alone. */
    SERVICE(60_000),
    ALERT(5_000),

    /** Text messages, when the relay cannot be reached. */
    TEXT(30_000),
    LOCATION(5_000),
    AUDIO(15_000),
    VIDEO(60_000),
}

data class SosRef(val sosId: String, val startedAt: Long, val drill: Boolean)

sealed interface SosModel {
    data object Idle : SosModel

    /**
     * @property failures how often each part has failed in a row. Parts that work are not in it.
     * @property dropped parts given up for the moment because of heat or a low battery.
     * @property heldAt when the child held the button for this one, on the clock that runs from boot. Null
     * after a restart.
     */
    data class Active(
        val sos: SosRef,
        val failures: Map<Part, Int> = emptyMap(),
        val dropped: Set<Part> = emptySet(),
        val heldAt: Long? = null,
    ) : SosModel
}

sealed interface SosEvent {
    /** The child has held the button, [at] on the clock that runs from boot. [sos] is what to begin. */
    data class Held(val sos: SosRef, val at: Long) : SosEvent

    /** An SOS was already active when this process started. */
    data class Resumed(val sos: SosRef) : SosEvent
    data class Working(val sosId: String, val part: Part) : SosEvent
    data class Failed(val sosId: String, val part: Part) : SosEvent
    data class Strained(val strain: Strain) : SosEvent

    /** Somebody says it is over. Only a parent may. */
    data class EndAsked(val sosId: String, val byParent: Boolean) : SosEvent

    /** Practice has lasted long enough, or whoever holds the phone has stopped it. It never ends a real one. */
    data class PracticeOver(val sosId: String) : SosEvent

    /** The saved SOS has gone, because this phone has left its family. */
    data class Forgotten(val sosId: String) : SosEvent
}

/** What to do, in order. One that fails or hangs must not keep the next from being done. */
sealed interface SosEffect {
    /** Puts it in the place of any earlier one, so that there is no moment without an SOS. */
    data class Save(val sos: SosRef) : SosEffect
    data class Forget(val sosId: String) : SosEffect
    data object StayAwake : SosEffect

    /** Replaces the part if it is already running. */
    data class Start(val sos: SosRef, val part: Part, val afterMillis: Long = 0) : SosEffect
    data class Stop(val part: Part) : SosEffect
    data object DisplayOff : SosEffect
    data object WatchStrain : SosEffect

    /** Sends [SosEvent.PracticeOver] after [SosMachine.PRACTICE_MILLIS]. It needs no network. */
    data class LimitPractice(val sosId: String) : SosEffect

    /** Tells the parents whether [part] works. */
    data class Report(val part: Part, val failing: Boolean) : SosEffect

    /** Gives back everything that [StayAwake], [WatchStrain] and the service took. */
    data object Release : SosEffect
}

data class SosStep(val model: SosModel, val effects: List<SosEffect> = emptyList())

/**
 * Decides everything about an SOS, and does nothing itself. Nothing here ends a real SOS except a parent's
 * word, or this phone leaving the family. Holding the button again can only put a new one in its place.
 */
object SosMachine {
    /** Two holds closer together than this are one call for help. */
    const val SAME_PRESS_MILLIS = 30_000L

    /** Practice records too, so it must not go on for long if nobody ends it. */
    const val PRACTICE_MILLIS = 5 * 60_000L

    fun next(model: SosModel, event: SosEvent): SosStep = when (model) {
        SosModel.Idle -> whenIdle(event)
        is SosModel.Active -> whenActive(model, event)
    }

    private fun whenIdle(event: SosEvent): SosStep = when (event) {
        is SosEvent.Held -> begin(event)
        is SosEvent.Resumed ->
            if (event.sos.drill) {
                // Practice does not outlive a restart.
                SosStep(SosModel.Idle, listOf(SosEffect.Forget(event.sos.sosId), SosEffect.Release))
            } else {
                SosStep(
                    SosModel.Active(event.sos),
                    // The display is left alone: the phone may have been restarted by somebody who is now using it.
                    listOf(SosEffect.StayAwake) + startAll(event.sos, firstParts + otherParts) + SosEffect.WatchStrain,
                )
            }
        else -> SosStep(SosModel.Idle)
    }

    private fun whenActive(model: SosModel.Active, event: SosEvent): SosStep = when (event) {
        is SosEvent.Held -> heldAgain(model, event)
        is SosEvent.Resumed -> SosStep(model)
        is SosEvent.Working -> working(model, event)
        is SosEvent.Failed -> failed(model, event)
        is SosEvent.Strained -> strained(model, event.strain)
        is SosEvent.EndAsked ->
            if (event.byParent && event.sosId == model.sos.sosId) end(listOf(SosEffect.Forget(event.sosId))) else SosStep(model)
        is SosEvent.PracticeOver ->
            if (model.sos.drill && event.sosId == model.sos.sosId) end(listOf(SosEffect.Forget(event.sosId))) else SosStep(model)
        is SosEvent.Forgotten -> if (event.sosId == model.sos.sosId) end(emptyList()) else SosStep(model)
    }

    private fun begin(event: SosEvent.Held, dropped: Set<Part> = emptySet()): SosStep {
        val sos = event.sos
        val limit = if (sos.drill) listOf(SosEffect.LimitPractice(sos.sosId)) else emptyList()
        return SosStep(
            SosModel.Active(sos, dropped = dropped, heldAt = event.at),
            listOf(SosEffect.Save(sos), SosEffect.StayAwake) + startAll(sos, firstParts) + SosEffect.DisplayOff +
                startAll(sos, otherParts - dropped) + SosEffect.WatchStrain + limit,
        )
    }

    /**
     * A child who presses again needs the parents again: they may have answered, or ended it, long ago. So it is
     * a new SOS, with its own alarm, and a late end for the earlier one cannot touch it. It is counted from the
     * press that began this one, so a child who keeps pressing is not kept waiting.
     */
    private fun heldAgain(model: SosModel.Active, event: SosEvent.Held): SosStep {
        val isNews = model.sos.drill || model.heldAt == null || event.at - model.heldAt >= SAME_PRESS_MILLIS
        if (!event.sos.drill && isNews) return begin(event, model.dropped)
        // It must look the same as the first time, whoever is holding the phone.
        return SosStep(model, listOf(SosEffect.DisplayOff) + startAll(model.sos, model.failures.keys.sorted()))
    }

    private fun working(model: SosModel.Active, event: SosEvent.Working): SosStep {
        if (event.sosId != model.sos.sosId || event.part !in model.failures) return SosStep(model)
        return SosStep(model.copy(failures = model.failures - event.part), listOf(SosEffect.Report(event.part, failing = false)))
    }

    private fun failed(model: SosModel.Active, event: SosEvent.Failed): SosStep {
        if (event.sosId != model.sos.sosId || event.part in model.dropped) return SosStep(model)
        val count = (model.failures[event.part] ?: 0) + 1
        return SosStep(
            model.copy(failures = model.failures + (event.part to count)),
            listOf(SosEffect.Report(event.part, failing = true), SosEffect.Start(model.sos, event.part, waitAfter(count, event.part))),
        )
    }

    /** One second, doubling. */
    private fun waitAfter(failures: Int, part: Part): Long =
        minOf(1_000L shl minOf(failures - 1, 10), part.longestWaitMillis)

    private fun strained(model: SosModel.Active, strain: Strain): SosStep {
        val dropped = Economy.droppedAt(strain, model.dropped)
        val stopped = (dropped - model.dropped).sortedDescending()
        val back = (model.dropped - dropped).sorted()
        return SosStep(
            model.copy(dropped = dropped, failures = model.failures - stopped.toSet()),
            stopped.flatMap { listOf(SosEffect.Stop(it), SosEffect.Report(it, failing = true)) } +
                back.flatMap { listOf(SosEffect.Report(it, failing = false), SosEffect.Start(model.sos, it)) },
        )
    }

    private fun end(first: List<SosEffect>) =
        SosStep(SosModel.Idle, first + Part.entries.sortedDescending().map { SosEffect.Stop(it) } + SosEffect.Release)

    private fun startAll(sos: SosRef, parts: List<Part>) = parts.map { SosEffect.Start(sos, it) }

    private val firstParts = listOf(Part.ALERT)
    private val otherParts = listOf(Part.LOCATION, Part.TEXT, Part.AUDIO, Part.VIDEO, Part.SERVICE)
}
