package io.github.pbassill.homeward.guard.device

import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.delay

/** Puts every protection in place, checks each one, and says which are not. Safe to repeat at any time. */
class Provisioning(private val device: DeviceControls) {
    /** @property lockedDown whether a parent has taken the last step, which turns USB debugging off. */
    suspend fun apply(installsAllowed: Boolean, lockedDown: Boolean): Set<StatusProblem> {
        if (!device.isDeviceOwner()) return setOf(StatusProblem.NOT_DEVICE_OWNER)
        val first = attempt(installsAllowed, lockedDown)
        if (first.isEmpty()) return first
        // Some settings take effect a moment after the call returns. Do not alarm parents about those.
        delay(SETTLE_MILLIS)
        return attempt(installsAllowed, lockedDown)
    }

    private fun attempt(installsAllowed: Boolean, lockedDown: Boolean): Set<StatusProblem> = buildSet {
        fun require(ok: Boolean, problem: StatusProblem) {
            if (!ok) add(problem)
        }
        require(device.canGrantSensors(), StatusProblem.SENSOR_GRANTS_NOT_ALLOWED)
        Protections.permissions.forEach { (permission, problem) -> require(device.grant(permission), problem) }
        device.grant(Protections.NETWORK)
        require(device.turnLocationOn(), StatusProblem.LOCATION_OFF)
        require(device.blockUninstall(true), StatusProblem.UNINSTALL_NOT_BLOCKED)
        require(device.blockForceStop(true), StatusProblem.FORCE_STOP_NOT_BLOCKED)
        require(device.turnAutomaticTimeOn(), StatusProblem.RESTRICTION_NOT_APPLIED)
        require(device.turnPrivateDnsOff(), StatusProblem.PRIVATE_DNS_NOT_OFF)
        Protections.restrictions.forEach { require(restrict(it, true), StatusProblem.RESTRICTION_NOT_APPLIED) }
        require(restrict(Protections.INSTALLS, !installsAllowed), StatusProblem.INSTALL_BLOCK_NOT_APPLIED)
        require(restrict(Protections.DEBUGGING, lockedDown) && lockedDown, StatusProblem.NOT_LOCKED_DOWN)
        require(device.isExemptFromBatterySaving(), StatusProblem.BATTERY_OPTIMISED)
        device.setLockScreenNotice(true)
        require(device.isManagedNoticeVisible(), StatusProblem.MANAGED_NOTICE_HIDDEN)
    }

    /** Between full checks, when only the install window has moved. */
    fun setInstalls(allowed: Boolean): Set<StatusProblem> =
        if (restrict(Protections.INSTALLS, !allowed)) emptySet() else setOf(StatusProblem.INSTALL_BLOCK_NOT_APPLIED)

    private fun restrict(restriction: String, on: Boolean): Boolean =
        device.hasRestriction(restriction) == on || device.setRestriction(restriction, on)

    private companion object {
        const val SETTLE_MILLIS = 1_000L
    }
}
