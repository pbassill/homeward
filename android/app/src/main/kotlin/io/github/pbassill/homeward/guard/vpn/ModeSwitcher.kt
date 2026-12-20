package io.github.pbassill.homeward.guard.vpn

import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.StatusProblem

/** @property ours whether Android keeps our tunnel on. @property lockdown whether it blocks whatever is outside the tunnel. */
data class AlwaysOn(val ours: Boolean, val lockdown: Boolean)

/** The two halves of the internet rules: our tunnel, and Android's own always-on setting. */
interface VpnControls {
    fun alwaysOn(): AlwaysOn

    /** Also starts our VPN service if it is not running. Says nothing about success: read [alwaysOn] back. */
    fun setAlwaysOn(lockdown: Boolean)

    /** Returns whether it is off now. */
    fun turnAlwaysOnOff(): Boolean

    /** Waits a short while for the service that [setAlwaysOn] started. */
    suspend fun awaitService(): Boolean

    /** The tunnel that is up, or null. */
    fun tunnel(): TunnelMode?

    /** Puts the tunnel for [mode] up and then takes the old one down. False if Android refused; the old one is then still up. */
    fun establish(mode: TunnelMode): Boolean

    fun closeTunnel()
}

/**
 * Moves between FILTER and BLOCK. The order matters:
 * - Entering BLOCK, the tunnel comes first and lockdown second.
 * - Leaving it, lockdown goes first. A tunnel that carries only DNS, with lockdown on, would cut off every app.
 *
 * If a step fails on the way into BLOCK, the rest is still done, because each half blocks by itself.
 * Homeward is outside both halves, so none of this touches an SOS.
 */
class ModeSwitcher(private val vpn: VpnControls) {
    /** Safe to repeat. Returns what is not as it should be. */
    suspend fun enter(mode: TunnelMode): Set<StatusProblem> = when (mode) {
        TunnelMode.BLOCK -> enterBlock()
        TunnelMode.FILTER -> enterFilter()
    }

    /** What is true now, whatever was asked for. */
    fun state(): FilterState {
        val alwaysOn = vpn.alwaysOn()
        return when {
            vpn.tunnel() == TunnelMode.BLOCK || (alwaysOn.ours && alwaysOn.lockdown) -> FilterState.BLOCKED
            vpn.tunnel() == TunnelMode.FILTER -> FilterState.ON
            else -> FilterState.OFF
        }
    }

    private suspend fun enterBlock(): Set<StatusProblem> {
        val before = vpn.alwaysOn()
        // Starts the service. Lockdown that is already on stays on, so that there is no gap after a crash.
        if (vpn.tunnel() == null) vpn.setAlwaysOn(lockdown = before.ours && before.lockdown)
        val tunnel = isUp(TunnelMode.BLOCK)
        if (vpn.alwaysOn() != AlwaysOn(ours = true, lockdown = true)) vpn.setAlwaysOn(lockdown = true)
        val after = vpn.alwaysOn()
        return buildSet {
            if (!tunnel) add(StatusProblem.VPN_NOT_RUNNING)
            if (!after.ours) add(StatusProblem.VPN_NOT_ALWAYS_ON)
            if (!after.lockdown) add(StatusProblem.VPN_LOCKDOWN_FAILED)
        }
    }

    private suspend fun enterFilter(): Set<StatusProblem> {
        val wanted = AlwaysOn(ours = true, lockdown = false)
        if (vpn.alwaysOn() != wanted || vpn.tunnel() == null) vpn.setAlwaysOn(lockdown = false)
        val after = vpn.alwaysOn()
        if (after.lockdown) return setOf(StatusProblem.VPN_LOCKDOWN_FAILED)
        val tunnel = isUp(TunnelMode.FILTER)
        return buildSet {
            if (!tunnel) add(StatusProblem.VPN_NOT_RUNNING)
            if (!after.ours) add(StatusProblem.VPN_NOT_ALWAYS_ON)
        }
    }

    private suspend fun isUp(mode: TunnelMode): Boolean = vpn.tunnel() == mode || (vpn.awaitService() && vpn.establish(mode))
}
