package io.github.pbassill.homeward.parent

import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.PhoneStatus
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.core.protocol.StatusProblem.LOCATION_OFF
import io.github.pbassill.homeward.core.protocol.StatusProblem.RECOVERY_CODE_NOT_SAVED
import io.github.pbassill.homeward.core.protocol.StatusProblem.WEB_FILTER_UNCONFIRMED
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettledWarningsTest {
    @Test
    fun `a parent hears when somebody settles a warning on the child's phone`() = runTest {
        val graph = FakeGraph(backgroundScope, Role.PARENT)
        val child = graph.family.info.value!!.children[0]
        val told = mutableListOf<StatusProblem>()
        fun watch() = backgroundScope.launch {
            SettledWarnings(graph) { who, what ->
                assertEquals(child, who)
                told += what
            }.run()
        }

        fun says(vararg problems: StatusProblem) {
            val status = PhoneStatus(1, 1, FilterState.ON, problems.map { it.name }, 50, "1")
            graph.peerStates.states.value = mapOf(child.id to PeerState(1, status, 1))
            runCurrent()
        }

        val first = watch()
        says()
        says(RECOVERY_CODE_NOT_SAVED, WEB_FILTER_UNCONFIRMED, LOCATION_OFF)
        assertEquals("a warning that comes is on the home screen already", emptyList<StatusProblem>(), told)
        says(WEB_FILTER_UNCONFIRMED)
        assertEquals(listOf(RECOVERY_CODE_NOT_SAVED), told)

        // It is remembered over a restart, and said once.
        first.cancel()
        watch()
        runCurrent()
        assertEquals(listOf(RECOVERY_CODE_NOT_SAVED), told)
        says()
        says()
        assertEquals(listOf(RECOVERY_CODE_NOT_SAVED, WEB_FILTER_UNCONFIRMED), told)
    }
}
