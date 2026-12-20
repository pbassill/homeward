package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.StatusProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SosStateFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val problems = FakeProblems()
    private val dir by lazy { File(folder.root, "sos") }
    private val sos = ActiveSos(Ids.random(), 1_760_000_000_000, drill = false)

    private fun state() = SosStateFile(dir, problems)

    @Test
    fun `survives a restart with its details until a parent ends it`() {
        val first = state()
        assertNull(first.active.value)
        assertTrue(first.begin(sos))
        assertTrue(first.update(sos.sosId) { it.copy(startEnvelope = "e", nextSeq = mapOf("audio" to 4)) })
        val second = state()
        assertEquals(sos.copy(startEnvelope = "e", nextSeq = mapOf("audio" to 4)), second.active.value)
        assertFalse(second.end(Ids.random()))
        assertTrue(second.end(sos.sosId))
        assertNull(state().active.value)
    }

    @Test
    fun `stays active when every copy of the details is damaged`() {
        state().apply {
            begin(sos.copy(drill = true))
            update(sos.sosId) { it.copy(startEnvelope = "e") }
        }
        dir.listFiles().orEmpty().filter { it.name.startsWith("details") }.forEach { it.writeText("rubbish") }
        assertEquals(sos.copy(drill = true), state().active.value)
        assertTrue(StatusProblem.STORAGE_DAMAGED in problems.current.value)
    }

    @Test
    fun `stays active when the marker is lost`() {
        state().begin(sos)
        dir.listFiles().orEmpty().filter { it.name.startsWith("active") }.forEach { it.delete() }
        assertEquals(sos, state().active.value)
    }

    @Test
    fun `a second SOS takes the place of the first, also after a restart`() {
        val second = ActiveSos(Ids.random(), sos.startedAt + 60_000, drill = false)
        state().apply {
            begin(sos)
            update(sos.sosId) { it.copy(startEnvelope = "e") }
            assertTrue(begin(second))
            assertEquals(second, active.value)
            assertFalse("a late end for the first", end(sos.sosId))
        }
        assertEquals(second, state().active.value)
        assertTrue(state().end(second.sosId))
        assertNull(state().active.value)
    }

    @Test
    fun `if the phone stopped in the middle of that, the newer one counts`() {
        val second = ActiveSos(Ids.random(), sos.startedAt + 60_000, drill = false)
        state().begin(sos)
        val first = dir.listFiles().orEmpty().filter { it.name.startsWith("active") }.associate { it.name to it.readBytes() }
        state().begin(second)
        first.forEach { (name, bytes) -> File(dir, name).writeBytes(bytes) }
        dir.listFiles().orEmpty().filter { it.name.startsWith("details") }.forEach { it.delete() }
        assertEquals(second, state().active.value)
    }

    @Test
    fun `is active in memory even if nothing can be written`() {
        dir.writeText("")
        val state = state()
        assertFalse(state.begin(sos))
        assertEquals(sos, state.active.value)
        assertTrue(StatusProblem.STORAGE_LOW in problems.current.value)
    }

    @Test
    fun `an update cannot change which SOS it is`() {
        val state = state().apply { begin(sos) }
        state.update(sos.sosId) { ActiveSos(Ids.random(), 1, drill = true) }
        assertEquals(sos, state.active.value)
    }
}
