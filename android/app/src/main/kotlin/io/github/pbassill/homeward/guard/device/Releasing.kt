package io.github.pbassill.homeward.guard.device

import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.guard.vpn.VpnControls

/** Undoes what [Provisioning] and the rest of the guard did, in reverse order, without a network. */
class Releasing(private val device: DeviceControls, private val vpn: VpnControls) {
    /**
     * Device Owner is given up last, because nothing can be undone after it. If something is left over, it
     * is kept so that a parent can try again. With [evenIfIncomplete] it is given up whatever is left, since
     * a parent must always be able to take Homeward off.
     *
     * Returns what could not be undone.
     */
    fun run(evenIfIncomplete: Boolean): Set<StatusProblem> {
        if (!device.isDeviceOwner()) return emptySet()
        val left = buildSet {
            fun require(ok: Boolean, problem: StatusProblem) {
                if (!ok) add(problem)
            }
            require(unrestrict(Protections.DEBUGGING), StatusProblem.RESTRICTION_NOT_APPLIED)
            require(vpn.turnAlwaysOnOff(), StatusProblem.VPN_LOCKDOWN_FAILED)
            vpn.closeTunnel()
            device.setLockScreenNotice(false)
            device.browsers().forEach { require(device.setSuspended(it, false), StatusProblem.RESTRICTION_NOT_APPLIED) }
            val managed = device.installedApps() + device.browsers() + BrowserPolicy.VANADIUM
            managed.filter(device::isInstalled).forEach {
                require(device.setAppSettings(it, emptyMap()), StatusProblem.WEB_FILTER_NOT_APPLIED)
            }
            require(unrestrict(Protections.INSTALLS), StatusProblem.INSTALL_BLOCK_NOT_APPLIED)
            Protections.restrictions.reversed().forEach { require(unrestrict(it), StatusProblem.RESTRICTION_NOT_APPLIED) }
            require(device.resetPrivateDns(), StatusProblem.PRIVATE_DNS_NOT_OFF)
            require(device.blockForceStop(false), StatusProblem.FORCE_STOP_NOT_BLOCKED)
            require(device.blockUninstall(false), StatusProblem.UNINSTALL_NOT_BLOCKED)
        }
        if (left.isNotEmpty() && !evenIfIncomplete) return left
        // The app keeps its permissions, but Settings can take them away again. Not worth keeping the phone for.
        Protections.permissions.keys.reversed().forEach(device::ungrant)
        device.ungrant(Protections.NETWORK)
        return if (device.clearDeviceOwner()) left else left + StatusProblem.RESTRICTION_NOT_APPLIED
    }

    private fun unrestrict(restriction: String) = !device.hasRestriction(restriction) || device.setRestriction(restriction, false)
}
