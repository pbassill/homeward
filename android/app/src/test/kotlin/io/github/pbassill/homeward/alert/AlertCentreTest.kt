package io.github.pbassill.homeward.alert

import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeFamily
import io.github.pbassill.homeward.contract.fakes.FakeGraph
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AlertCentreTest {
    private val clock = FakeClock()
    private val siren = FakeSiren()
    private val output = FakeOutput()
    private val family = FakeFamily.of(Role.PARENT)
    private val self = family.info.value!!.self
    private val parent2 = family.info.value!!.parents.first { it.id != self.id }
    private val children = family.info.value!!.children
    private val sos = Ids.random()

    private fun TestScope.graph(role: Role = Role.PARENT) =
        FakeGraph(backgroundScope, role, clock, if (role == Role.PARENT) family else FakeFamily.of(role))

    private fun FakeGraph.centre() = AlertCentre(this, siren, output).also { it.start() }

    private fun alert(child: String = children[0].id, age: Long = 0, drill: Boolean = false) =
        Alert(sos, child, startedAt = clock.now() - age, receivedAt = clock.now() - age, drill = drill)

    /** What the screens see, which follows a moment after the siren. */
    private fun AlertCentre.onlyAlert(): Alert = alerts.value.single()

    private fun FakeGraph.save(alert: Alert) = alerts.alerts.update { all -> listOf(alert) + all.filter { it.key != alert.key } }

    private fun incoming(payload: Payload, from: Int = 0) =
        Incoming(Ids.random(), children[from], Address.PARENTS, clock.now(), clock.now(), payload)

    @Test
    fun `the siren sounds until this phone acknowledges it`() = runTest {
        val graph = graph()
        val centre = graph.centre()
        val alert = alert()
        graph.save(alert)
        pass(clock, 60_000)
        assertTrue(siren.sounding)
        assertEquals(1, output.screens)
        assertTrue(output.awake > 1)
        assertEquals(FakeOutput.Shown(acknowledged = false, insistent = false), output.showing[alert.key])

        // The other parent having seen it does not silence this phone.
        graph.save(alert.copy(seenBy = setOf(parent2.id)))
        pass(clock, 10_000)
        assertTrue(siren.sounding)

        centre.acknowledge(alert)
        assertFalse(siren.sounding)
        assertEquals(listOf(sos), graph.alerts.seen)
        pass(clock, 60_000)
        assertFalse(siren.sounding)
        assertEquals("the other parent is told once", listOf(sos), graph.alerts.seen)
        assertTrue(output.showing.getValue(alert.key).acknowledged)
    }

    @Test
    fun `a drill sounds the same siren`() = runTest {
        val graph = graph()
        graph.centre()
        graph.save(alert(drill = true))
        runCurrent()
        assertTrue(siren.sounding)
    }

    @Test
    fun `a restart goes on sounding and an acknowledged alert stays quiet`() = runTest {
        val graph = graph()
        val alert = alert()
        graph.save(alert)
        graph.centre()
        runCurrent()
        siren.sounding = false
        val restarted = graph.centre()
        runCurrent()
        assertTrue(siren.sounding)
        restarted.acknowledge(alert)
        graph.centre()
        pass(clock, 10_000)
        assertFalse(siren.sounding)
    }

    @Test
    fun `broken notifications and screens do not stop the siren`() = runTest {
        output.fault = IllegalStateException("no notifications today")
        val graph = graph()
        val centre = graph.centre()
        val alert = alert()
        graph.save(alert)
        pass(clock, 20_000)
        assertTrue(siren.sounding)
        centre.acknowledge(alert)
        assertFalse(siren.sounding)
    }

    @Test
    fun `a missing library is survived like any other fault`() = runTest {
        output.fault = NoClassDefFoundError("gone")
        val graph = graph()
        graph.centre()
        graph.save(alert())
        pass(clock, 10_000)
        assertTrue(siren.sounding)
    }

    @Test
    fun `without a siren the notification makes the noise and the siren is tried again`() = runTest {
        siren.fault = IllegalStateException("audio is broken")
        val graph = graph()
        graph.centre()
        val alert = alert()
        graph.save(alert)
        runCurrent()
        assertEquals(FakeOutput.Shown(acknowledged = false, insistent = true), output.showing[alert.key])
        siren.fault = null
        pass(clock, AlertCentre.CHECK_MILLIS)
        assertTrue(siren.sounding)
        assertFalse(output.showing.getValue(alert.key).insistent)
    }

    @Test
    fun `an alert that is not in the history still sounds before the handler returns`() = runTest {
        val graph = graph()
        val centre = graph.centre()
        centre.onSos(incoming(Payload.SosStart(sos, clock.now(), loc(1), drill = false)))
        runCurrent()
        assertTrue(siren.sounding)
        val alert = centre.onlyAlert()
        assertEquals(1, alert.locations.size)
        centre.onSos(incoming(Payload.SosLocation(sos, loc(2))))
        runCurrent()
        assertEquals(2, centre.onlyAlert().locations.size)

        assertTrue(centre.end(alert))
        assertFalse(siren.sounding)
        assertEquals(setOf(children[0].id, Address.PARENTS), graph.link.sent.map { it.to }.toSet())
        assertTrue(graph.link.payloads.all { it is Payload.SosEnd })
    }

    @Test
    fun `a location without its start is an alert`() = runTest {
        val centre = graph().centre()
        centre.onSos(incoming(Payload.SosLocation(sos, loc(1))))
        runCurrent()
        assertTrue(siren.sounding)
        assertFalse("not known to be a drill, so it is real", centre.onlyAlert().drill)
    }

    @Test
    fun `two children at once are two alerts even under one id`() = runTest {
        val graph = graph()
        val centre = graph.centre()
        val (one, two) = alert(children[0].id) to alert(children[1].id)
        graph.save(one)
        graph.save(two)
        runCurrent()
        centre.acknowledge(one)
        assertTrue(siren.sounding)
        centre.acknowledge(two)
        assertFalse(siren.sounding)
    }

    @Test
    fun `the end of an SOS silences it and is announced`() = runTest {
        val graph = graph()
        graph.centre()
        val alert = alert()
        graph.save(alert)
        runCurrent()
        graph.save(alert.copy(endedAt = clock.now(), endedBy = parent2.id))
        runCurrent()
        assertFalse(siren.sounding)
        assertEquals(listOf(Triple(alert.key, false, false)), output.over)
        pass(clock, 30_000)
        assertEquals(1, output.over.size)
    }

    @Test
    fun `I'm OK does not silence anything`() = runTest {
        val graph = graph()
        graph.centre()
        graph.save(alert().copy(safeAt = clock.now()))
        runCurrent()
        assertTrue(siren.sounding)
    }

    @Test
    fun `an old SOS whose end follows at once makes no noise`() = runTest {
        val graph = graph()
        graph.centre()
        val old = alert(age = 3_600_000)
        graph.save(old)
        pass(clock, 2_000)
        graph.save(old.copy(endedAt = clock.now(), endedBy = parent2.id))
        pass(clock, 20_000)
        assertEquals(0, siren.starts)
        assertEquals(listOf(Triple(old.key, false, true)), output.over)
    }

    @Test
    fun `an old SOS that is still going on does sound`() = runTest {
        val graph = graph()
        graph.centre()
        graph.save(alert(age = 3_600_000))
        pass(clock, AlertCentre.SETTLE_MILLIS + AlertCentre.CHECK_MILLIS)
        assertTrue(siren.sounding)
    }

    @Test
    fun `an acknowledgement counts even if the disk is full`() = runTest {
        val graph = graph()
        graph.stores.full = true
        val centre = graph.centre()
        val alert = alert()
        graph.save(alert)
        runCurrent()
        centre.acknowledge(alert)
        pass(clock, 10_000)
        assertFalse(siren.sounding)
    }

    @Test
    fun `an SOS that could not be ended is reported and stays`() = runTest {
        val graph = graph()
        val centre = graph.centre()
        centre.onSos(incoming(Payload.SosStart(sos, clock.now(), null, drill = false)))
        runCurrent()
        graph.link.failure = IllegalStateException("not unlocked yet")
        assertFalse(centre.end(centre.onlyAlert()))
        assertTrue(centre.onlyAlert().isActive)
        assertTrue(siren.sounding)
    }

    @Test
    fun `a child's phone never sounds`() = runTest {
        val graph = graph(Role.CHILD)
        val centre = graph.centre()
        centre.onSos(incoming(Payload.SosStart(sos, clock.now(), null, drill = false)))
        runCurrent()
        graph.save(alert())
        pass(clock, 10_000)
        assertEquals(0, siren.starts)
        assertTrue(output.showing.isEmpty())
    }

    @Test
    fun `the siren test stops by itself but not during an SOS`() = runTest {
        val graph = graph()
        val centre = graph.centre()
        val quiet = launch { assertTrue(centre.testSiren(3_000)) }
        pass(clock, 1_000)
        assertTrue(siren.sounding)
        pass(clock, 3_000)
        assertTrue(quiet.isCompleted)
        assertFalse(siren.sounding)

        launch { centre.testSiren(3_000) }
        pass(clock, 1_000)
        graph.save(alert())
        pass(clock, 10_000)
        assertTrue(siren.sounding)
    }
}
