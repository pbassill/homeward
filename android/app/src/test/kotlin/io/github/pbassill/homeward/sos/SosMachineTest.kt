package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.sos.SosEffect.DisplayOff
import io.github.pbassill.homeward.sos.SosEffect.Forget
import io.github.pbassill.homeward.sos.SosEffect.Release
import io.github.pbassill.homeward.sos.SosEffect.Report
import io.github.pbassill.homeward.sos.SosEffect.Save
import io.github.pbassill.homeward.sos.SosEffect.Start
import io.github.pbassill.homeward.sos.SosEffect.StayAwake
import io.github.pbassill.homeward.sos.SosEffect.Stop
import io.github.pbassill.homeward.sos.SosEffect.WatchStrain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SosMachineTest {
    private val sos = SosRef("a", START, drill = false)
    private val other = SosRef("b", START + 1, drill = false)
    private val active = SosModel.Active(sos)

    private fun after(model: SosModel, vararg events: SosEvent): SosStep =
        events.fold(SosStep(model)) { step, event -> SosMachine.next(step.model, event) }

    @Test
    fun `starts in exactly the order the architecture asks for`() {
        val step = after(SosModel.Idle, SosEvent.Held(sos))
        assertEquals(active, step.model)
        assertEquals(
            listOf(
                Save(sos), StayAwake, Start(sos, Part.ALERT), DisplayOff, Start(sos, Part.LOCATION), Start(sos, Part.TEXT),
                Start(sos, Part.AUDIO), Start(sos, Part.VIDEO), Start(sos, Part.SERVICE), WatchStrain,
            ),
            step.effects,
        )
    }

    @Test
    fun `resumes everything, without saving again or touching the display`() {
        val step = after(SosModel.Idle, SosEvent.Resumed(sos))
        assertEquals(active, step.model)
        assertEquals(Part.entries.toSet(), step.effects.filterIsInstance<Start>().map { it.part }.toSet())
        assertEquals(Start(sos, Part.ALERT), step.effects.first { it is Start })
        assertFalse(step.effects.any { it is Save || it is DisplayOff })
        assertEquals("resuming twice changes nothing", SosStep(active), after(active, SosEvent.Resumed(sos)))
    }

    @Test
    fun `nothing but a hold or a resume begins an SOS`() {
        val others = Part.entries.flatMap { listOf(SosEvent.Working("a", it), SosEvent.Failed("a", it)) } +
            listOf(
                SosEvent.Strained(Strain(heat = 6)), SosEvent.EndAsked("a", byParent = true), SosEvent.EndAsked("a", byParent = false),
                SosEvent.Forgotten("a"),
            )
        for (event in others) assertEquals("$event", SosStep(SosModel.Idle), after(SosModel.Idle, event))
    }

    @Test
    fun `every part that fails is reported and started again, and no other part is touched`() {
        for (part in Part.entries) {
            val step = after(active, SosEvent.Failed("a", part))
            assertEquals(listOf(Report(part, failing = true), Start(sos, part, 1_000)), step.effects)
            assertEquals(mapOf(part to 1), (step.model as SosModel.Active).failures)
        }
    }

    @Test
    fun `waits longer after each failure, up to a limit, and never gives up`() {
        for (part in Part.entries) {
            var model: SosModel = active
            val waits = (1..200).map {
                val step = after(model, SosEvent.Failed("a", part))
                model = step.model
                (step.effects.last() as Start).afterMillis
            }
            assertEquals(waits.sorted(), waits)
            assertEquals(part.longestWaitMillis, waits.last())
        }
        assertTrue("the alert is never left for long", Part.ALERT.longestWaitMillis <= 5_000)
    }

    @Test
    fun `a part that works again starts from the shortest wait next time`() {
        val failing = after(active, SosEvent.Failed("a", Part.VIDEO), SosEvent.Failed("a", Part.VIDEO)).model
        val working = after(failing, SosEvent.Working("a", Part.VIDEO))
        assertEquals(SosStep(active, listOf(Report(Part.VIDEO, failing = false))), working)
        assertEquals(1_000, (after(working.model, SosEvent.Failed("a", Part.VIDEO)).effects.last() as Start).afterMillis)
        assertEquals("there is nothing to say if it never failed", SosStep(active), after(active, SosEvent.Working("a", Part.VIDEO)))
    }

    @Test
    fun `holding again changes nothing but looks the same, and hurries what has failed`() {
        val failing = after(active, SosEvent.Failed("a", Part.VIDEO), SosEvent.Failed("a", Part.ALERT)).model
        assertEquals(SosStep(active, listOf(DisplayOff)), after(active, SosEvent.Held(other)))
        assertEquals(
            SosStep(failing, listOf(DisplayOff, Start(sos, Part.ALERT), Start(sos, Part.VIDEO))),
            after(failing, SosEvent.Held(other)),
        )
    }

    @Test
    fun `practice never replaces a real SOS, but a real one replaces practice`() {
        val drill = SosRef("d", START, drill = true)
        assertEquals(active, after(active, SosEvent.Held(drill)).model)
        val step = after(SosModel.Active(drill), SosEvent.Held(sos))
        assertEquals(active, step.model)
        assertEquals(listOf(Forget("d"), Save(sos), StayAwake, Start(sos, Part.ALERT), DisplayOff), step.effects.take(5))
        assertEquals(Part.entries.toSet(), step.effects.filterIsInstance<Start>().map { it.part }.toSet())
    }

    @Test
    fun `a real SOS after practice does not wake what heat has stopped`() {
        val hot = SosModel.Active(SosRef("d", START, drill = true), dropped = setOf(Part.VIDEO))
        val step = after(hot, SosEvent.Held(sos))
        assertEquals(setOf(Part.VIDEO), (step.model as SosModel.Active).dropped)
        assertFalse(step.effects.any { it is Start && it.part == Part.VIDEO })
    }

    @Test
    fun `only a parent ends it, and only this one`() {
        assertEquals(SosStep(active), after(active, SosEvent.EndAsked("b", byParent = true)))
        assertEquals(SosStep(active), after(active, SosEvent.EndAsked("a", byParent = false)))
        val step = after(active, SosEvent.EndAsked("a", byParent = true))
        assertEquals(SosModel.Idle, step.model)
        assertEquals(Forget("a"), step.effects.first())
        assertEquals(Part.entries.toSet(), step.effects.filterIsInstance<Stop>().map { it.part }.toSet())
        assertEquals(Release, step.effects.last())
    }

    @Test
    fun `leaving the family ends it, but only if it is this one that was forgotten`() {
        assertEquals(SosStep(active), after(active, SosEvent.Forgotten("b")))
        val step = after(active, SosEvent.Forgotten("a"))
        assertEquals(SosModel.Idle, step.model)
        assertFalse(step.effects.any { it is Forget })
    }

    @Test
    fun `heat and a low battery stop video and then sound, and never anything else`() {
        val low = after(active, SosEvent.Strained(Strain(battery = 12)))
        assertEquals(listOf(Stop(Part.VIDEO), Report(Part.VIDEO, failing = true)), low.effects)
        val lower = after(low.model, SosEvent.Strained(Strain(battery = 4)))
        assertEquals(listOf(Stop(Part.AUDIO), Report(Part.AUDIO, failing = true)), lower.effects)
        val worst = after(lower.model, SosEvent.Strained(Strain(heat = 6, battery = 0)))
        assertEquals(emptyList<SosEffect>(), worst.effects)
        val charging = after(worst.model, SosEvent.Strained(Strain(battery = 4, charging = true)))
        assertEquals(active, charging.model)
        assertEquals(listOf(Part.AUDIO, Part.VIDEO), charging.effects.filterIsInstance<Start>().map { it.part })
    }

    @Test
    fun `a part that was stopped for heat stays stopped when its failure arrives late`() {
        val hot = after(active, SosEvent.Failed("a", Part.VIDEO), SosEvent.Strained(Strain(heat = 3))).model
        assertEquals(SosModel.Active(sos, dropped = setOf(Part.VIDEO)), hot)
        assertEquals(SosStep(hot), after(hot, SosEvent.Failed("a", Part.VIDEO)))
        assertEquals(listOf(DisplayOff), after(hot, SosEvent.Held(other)).effects)
    }

    @Test
    fun `news from an SOS that is over is ignored`() {
        for (part in Part.entries) {
            assertEquals(SosStep(active), after(active, SosEvent.Failed("old", part)))
            assertEquals(SosStep(active), after(active, SosEvent.Working("old", part)))
        }
    }

    /** Whatever happens, in whatever order, only a parent's word about this SOS, or leaving, may end it. */
    @Test
    fun `no mixture of other events ends it or loses the alert or the location`() {
        val random = kotlin.random.Random(7)
        repeat(300) {
            var model: SosModel = after(SosModel.Idle, SosEvent.Held(sos)).model
            repeat(100) {
                val part = Part.entries.random(random)
                val event = when (random.nextInt(8)) {
                    0 -> SosEvent.Held(SosRef("x", START, drill = random.nextBoolean()))
                    1 -> SosEvent.Resumed(other)
                    2 -> SosEvent.Working("a", part)
                    3, 4 -> SosEvent.Failed("a", part)
                    5 -> SosEvent.Strained(Strain(random.nextInt(7), random.nextInt(101), random.nextBoolean()))
                    6 -> SosEvent.EndAsked("a", byParent = false)
                    else -> SosEvent.EndAsked("b", byParent = true)
                }
                val step = SosMachine.next(model, event)
                assertEquals(sos, (step.model as SosModel.Active).sos)
                val stopped = step.effects.filterIsInstance<Stop>().map { it.part }
                assertTrue("$event stopped $stopped", stopped.all { it == Part.AUDIO || it == Part.VIDEO })
                model = step.model
            }
        }
    }
}
