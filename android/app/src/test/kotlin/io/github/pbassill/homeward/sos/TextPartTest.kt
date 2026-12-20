package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPartTest {
    private fun away(check: (SosWorld) -> Unit) = runTest {
        check(SosWorld(this).also { it.link.reachable.value = false })
    }

    @Test
    fun `no text if the relay answers in time`() = away { world ->
        world.hold()
        world.pass(19_000)
        world.link.reachable.value = true
        world.pass(3_600_000)
        assertEquals(emptyList<Any>(), world.texts)
    }

    @Test
    fun `without a place it says so, and texts again once there is one`() = away { world ->
        world.hold()
        world.pass(21_000)
        assertEquals(listOf("drill=false place=null"), world.texts.map { it.second }.distinct())
        world.place(lat = 51.25)
        world.pass(31_000)
        assertEquals(4, world.texts.size)
        assertEquals("drill=false place=51.25", world.texts.last().second)
        world.pass(3_600_000)
        assertEquals("a child who stays put is not texted about again", 4, world.texts.size)
    }

    @Test
    fun `one number that fails does not stop the other, and is tried again by itself`() = away { world ->
        val (first, second) = world.numbers
        world.textWorks = { it != first }
        world.place()
        world.hold()
        world.pass(21_000)
        assertEquals(listOf(second), world.texts.map { it.first })
        assertTrue(StatusProblem.SOS_SMS_FAILED in world.problems.current.value)
        world.textWorks = { number -> if (number == first) throw SecurityException("no") else true }
        world.pass(31_000)
        assertEquals(1, world.texts.size)
        world.textWorks = { true }
        world.pass(31_000)
        assertEquals(listOf(second, first), world.texts.map { it.first })
        assertFalse(StatusProblem.SOS_SMS_FAILED in world.problems.current.value)
    }

    @Test
    fun `numbers that arrive during the SOS are used, and none at all is not a failure`() = away { world ->
        world.numbers.clear()
        world.hold()
        world.pass(60_000)
        assertFalse(StatusProblem.SOS_SMS_FAILED in world.problems.current.value)
        world.numbers += "+447700900789"
        world.pass(31_000)
        assertEquals(listOf("+447700900789"), world.texts.map { it.first })
    }

    @Test
    fun `practice texts say so`() = away { world ->
        world.hold(drill = true)
        world.pass(21_000)
        assertTrue(world.texts.all { "drill=true" in it.second })
    }
}
