package io.github.pbassill.homeward.parent

import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.parent.internet.PolicyBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ParentsChangeTest {
    private val family = FakeFamily.of(Role.PARENT)
    private val child = family.info.value!!.children[0].id

    private fun TestScope.graph() = FakeGraph(backgroundScope, Role.PARENT, FakeClock(), family)

    private fun FakeGraph.book() = PolicyBook(stores, family, link, peerStates, clock)

    private fun FakeGraph.copies() = link.sent.count { it.payload is Payload.PolicyCopy }

    private fun CoroutineScope.watch(graph: FakeGraph, book: PolicyBook) = launch { ParentsChange(graph, book).run() }

    @Test
    fun `the rules and the ends go to a parent who joins, once, and again when one leaves`() = runTest {
        val graph = graph()
        val book = graph.book()
        book.save(child, book.current(child), book.current(child).copy(strictDns = true))
        val before = graph.copies()
        val first = backgroundScope.watch(graph, book)
        runCurrent()
        assertEquals("the parents it has known all along", before, graph.copies())

        val third = Peer(Ids.random(), Role.PARENT, "Parent 3")
        family.info.update { it?.copy(others = it.others + third) }
        runCurrent()
        assertEquals(before + 1, graph.copies())
        assertEquals(1, graph.alerts.sharedEnds)

        first.cancel()
        backgroundScope.watch(graph, book)
        runCurrent()
        assertEquals("not again after a restart", before + 1, graph.copies())

        family.info.update { it?.copy(others = it.others - third) }
        runCurrent()
        assertEquals(before + 2, graph.copies())
        assertEquals(2, graph.alerts.sharedEnds)
    }

    @Test
    fun `it tries again until everything is on its way`() = runTest {
        val graph = graph()
        val book = graph.book()
        book.save(child, book.current(child), book.current(child).copy(strictDns = true))
        val before = graph.copies()
        backgroundScope.watch(graph, book)
        runCurrent()
        graph.link.failure = IllegalStateException("the disk is full")
        family.info.update { it?.copy(others = it.others + Peer(Ids.random(), Role.PARENT, "Parent 3")) }
        runCurrent()
        assertEquals(before, graph.copies())
        graph.link.failure = null
        advanceTimeBy(ParentsChange.AGAIN_MILLIS + 1)
        runCurrent()
        assertEquals(before + 1, graph.copies())
    }
}
