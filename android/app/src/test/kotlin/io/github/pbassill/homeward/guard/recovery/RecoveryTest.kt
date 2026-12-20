package io.github.pbassill.homeward.guard.recovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryTest {
    private val fast = 10

    @Test
    fun `codes are easy to copy and never the same`() {
        val codes = List(200) { RecoveryCode.generate() }
        assertEquals(200, codes.toSet().size)
        for (code in codes) assertTrue(Regex("([0-9A-HJKMNP-TV-Z]{4}-){3}[0-9A-HJKMNP-TV-Z]{4}").matches(code))
    }

    @Test
    fun `handwriting and typing habits are forgiven, wrong codes are not`() {
        val saved = RecoveryCode.hash("0123-4567-89AB-CDE1", fast)
        for (typed in listOf("0123-4567-89AB-CDE1", "o123 4567 89ab cdel", " 0I23456789abcdei ", "0123–4567–89AB–CDE1")) {
            assertTrue(typed, RecoveryCode.matches(typed, saved))
        }
        for (typed in listOf("", "0123", "0123-4567-89AB-CDE2", "0123-4567-89AB-CDE11", "U123-4567-89AB-CDE1")) {
            assertFalse(typed, RecoveryCode.matches(typed, saved))
        }
    }

    @Test
    fun `only a salted slow hash is kept`() {
        val code = RecoveryCode.generate()
        val one = RecoveryCode.hash(code)
        assertTrue("slow enough", one.rounds >= 600_000)
        assertNotEquals(one.hash, RecoveryCode.hash(code, fast).hash)
        assertNotEquals(one.salt, RecoveryCode.hash(code, fast).salt)
        assertTrue(RecoveryCode.matches(code, one))
        assertFalse(one.toString().contains(one.hash))
        assertFalse("a damaged record opens nothing", RecoveryCode.matches(code, one.copy(salt = "!")))
        assertNull(RecoveryCode.normalise("not a code"))
    }

    @Test
    fun `each wrong guess costs more, up to an hour`() {
        var delay = GuessDelay()
        assertEquals(0, delay.remaining(0))
        val waits = List(40) {
            delay = delay.afterFailure(1_000)
            delay.remaining(1_000)
        }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L), waits.take(4))
        assertEquals(waits.sorted(), waits)
        assertEquals(3_600_000L, waits.last())
        assertEquals(0, delay.remaining(1_000 + 3_600_000))
    }

    @Test
    fun `restarting the phone never shortens the wait`() {
        val delay = List(6) { 0 }.fold(GuessDelay()) { all, _ -> all.afterFailure(500_000) }
        val full = delay.remaining(500_000)
        assertEquals(160_000, full)
        assertEquals("just after a restart", full - 2_000, delay.remaining(2_000))
        assertEquals(0, delay.remaining(160_000))
        assertTrue("the phone has been up for longer than before the restart", delay.remaining(510_000) >= 0)
    }
}
