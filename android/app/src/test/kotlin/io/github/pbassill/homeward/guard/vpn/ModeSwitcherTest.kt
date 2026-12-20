package io.github.pbassill.homeward.guard.vpn

import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.FakeVpn
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeSwitcherTest {
    private val vpn = FakeVpn()
    private val switcher = ModeSwitcher(vpn)

    private suspend fun start(mode: TunnelMode) {
        assertEquals(emptySet<StatusProblem>(), switcher.enter(mode))
        vpn.steps.clear()
    }

    @Test
    fun `the first start asks Android to run the service and then puts up the filter`() = runTest {
        assertEquals(emptySet<StatusProblem>(), switcher.enter(TunnelMode.FILTER))
        assertEquals(listOf("always on", "establish FILTER"), vpn.steps)
        assertEquals(FilterState.ON, switcher.state())
    }

    @Test
    fun `entering BLOCK puts the tunnel up before lockdown`() = runTest {
        start(TunnelMode.FILTER)
        assertEquals(emptySet<StatusProblem>(), switcher.enter(TunnelMode.BLOCK))
        assertEquals(listOf("establish BLOCK", "always on, lockdown"), vpn.steps)
        assertEquals(FilterState.BLOCKED, switcher.state())
    }

    @Test
    fun `leaving BLOCK lifts lockdown before the filter goes up`() = runTest {
        start(TunnelMode.BLOCK)
        assertEquals(emptySet<StatusProblem>(), switcher.enter(TunnelMode.FILTER))
        assertEquals(listOf("always on", "establish FILTER"), vpn.steps)
        assertEquals(FilterState.ON, switcher.state())
    }

    @Test
    fun `nothing is touched when it is already right`() = runTest {
        for (mode in TunnelMode.entries) {
            start(mode)
            switcher.enter(mode)
            assertEquals(emptyList<String>(), vpn.steps)
        }
    }

    @Test
    fun `after a crash during BLOCK lockdown is never lifted`() = runTest {
        start(TunnelMode.BLOCK)
        vpn.crash()
        assertEquals("lockdown alone still blocks", FilterState.BLOCKED, switcher.state())
        assertEquals(emptySet<StatusProblem>(), switcher.enter(TunnelMode.BLOCK))
        assertEquals(listOf("always on, lockdown", "establish BLOCK"), vpn.steps)
    }

    @Test
    fun `after a crash during FILTER the filter comes back`() = runTest {
        start(TunnelMode.FILTER)
        vpn.crash()
        assertEquals(FilterState.OFF, switcher.state())
        switcher.enter(TunnelMode.FILTER)
        assertEquals(FilterState.ON, switcher.state())
    }

    @Test
    fun `if the tunnel fails on the way into BLOCK, lockdown is still applied`() = runTest {
        start(TunnelMode.FILTER)
        vpn.refuseTunnel = true
        assertEquals(setOf(StatusProblem.VPN_NOT_RUNNING), switcher.enter(TunnelMode.BLOCK))
        assertEquals(AlwaysOn(ours = true, lockdown = true), vpn.alwaysOn())
        assertEquals(FilterState.BLOCKED, switcher.state())
    }

    @Test
    fun `if lockdown fails, the tunnel still blocks and parents are told`() = runTest {
        start(TunnelMode.FILTER)
        vpn.refuseAlwaysOn = true
        assertEquals(setOf(StatusProblem.VPN_LOCKDOWN_FAILED), switcher.enter(TunnelMode.BLOCK))
        assertEquals(TunnelMode.BLOCK, vpn.tunnel())
        assertEquals(FilterState.BLOCKED, switcher.state())
    }

    @Test
    fun `if lockdown cannot be lifted, the DNS-only tunnel is not put up under it`() = runTest {
        start(TunnelMode.BLOCK)
        vpn.refuseAlwaysOn = true
        assertEquals(setOf(StatusProblem.VPN_LOCKDOWN_FAILED), switcher.enter(TunnelMode.FILTER))
        assertFalse("establish FILTER" in vpn.steps)
        assertEquals("the truth is reported, not the wish", FilterState.BLOCKED, switcher.state())
    }

    @Test
    fun `a service that Android does not start is reported`() = runTest {
        vpn.refuseService = true
        assertEquals(setOf(StatusProblem.VPN_NOT_RUNNING), switcher.enter(TunnelMode.FILTER))
        assertEquals(FilterState.OFF, switcher.state())
    }

    @Test
    fun `from every state and with every failure, the two rules hold`() = runTest {
        for (from in TunnelMode.entries) for (to in TunnelMode.entries) for (crashed in listOf(false, true)) for (failures in 0..7) {
            val vpn = FakeVpn()
            val switcher = ModeSwitcher(vpn)
            switcher.enter(from)
            if (crashed) vpn.crash()
            vpn.refuseTunnel = failures and 1 != 0
            vpn.refuseAlwaysOn = failures and 2 != 0
            vpn.refuseService = failures and 4 != 0
            val problems = switcher.enter(to)
            val case = "$from to $to, crashed $crashed, failures $failures"
            assertFalse("$case: the filter was put up under lockdown", vpn.filterUnderLockdown)
            val wanted = if (to == TunnelMode.BLOCK) FilterState.BLOCKED else FilterState.ON
            if (switcher.state() != wanted) assertTrue("$case: failed in silence", problems.isNotEmpty())
            if (from == TunnelMode.BLOCK && to == TunnelMode.BLOCK) assertTrue("$case: a gap in the block", vpn.alwaysOn().lockdown)
        }
    }

    @Test
    fun `our own app is outside the tunnel in both modes, and besides it only what finds the phone indoors`() {
        for (mode in TunnelMode.entries) assertEquals(listOf("own.app", "app.grapheneos.networklocation"), TunnelSpec.of(mode, "own.app").excluded)
    }

    @Test
    fun `FILTER carries only DNS and BLOCK carries everything`() {
        val filter = TunnelSpec.of(TunnelMode.FILTER, "own.app")
        assertEquals(filter.dnsServers.toSet(), filter.routes.map { it.address }.toSet())
        assertEquals(setOf(32, 128), filter.routes.map { it.prefix }.toSet())
        val block = TunnelSpec.of(TunnelMode.BLOCK, "own.app")
        assertEquals(listOf(Subnet("0.0.0.0", 0), Subnet("::", 0)), block.routes)
        assertEquals("the same DNS servers, so that questions are refused at once", filter.dnsServers, block.dnsServers)
        for (server in filter.dnsServers) assertTrue(TunnelSpec.isDnsServer(java.net.InetAddress.getByName(server).address))
    }
}
