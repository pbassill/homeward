package io.github.pbassill.homeward.guard

import io.github.pbassill.homeward.guard.device.DeviceControls
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.guard.vpn.AlwaysOn
import io.github.pbassill.homeward.guard.vpn.TunnelMode
import io.github.pbassill.homeward.guard.vpn.VpnControls

/** Behaves as Android is documented to, and writes down every change in order. */
class FakeVpn(val steps: MutableList<String> = mutableListOf()) : VpnControls {
    private var state = AlwaysOn(ours = false, lockdown = false)
    private var running = false
    private var tunnel: TunnelMode? = null

    var refuseTunnel = false
    var refuseAlwaysOn = false
    var refuseService = false

    /** Whether apps were ever cut off by a tunnel for DNS only, with lockdown on, that somebody meant as FILTER. */
    var filterUnderLockdown = false
        private set

    fun crash() {
        running = false
        tunnel = null
    }

    override fun alwaysOn() = state

    override fun setAlwaysOn(lockdown: Boolean) {
        steps += if (lockdown) "always on, lockdown" else "always on"
        if (refuseAlwaysOn) return
        state = AlwaysOn(ours = true, lockdown = lockdown)
        if (!refuseService) running = true
    }

    override fun turnAlwaysOnOff(): Boolean {
        steps += "always on off"
        if (refuseAlwaysOn) return false
        state = AlwaysOn(ours = false, lockdown = false)
        return true
    }

    override suspend fun awaitService() = running

    override fun tunnel() = tunnel

    override fun establish(mode: TunnelMode): Boolean {
        steps += "establish $mode"
        if (refuseTunnel || !running) return false
        if (mode == TunnelMode.FILTER && state.lockdown) filterUnderLockdown = true
        tunnel = mode
        return true
    }

    override fun closeTunnel() {
        steps += "close tunnel"
        tunnel = null
    }
}

/** A phone that does as it is told, apart from what is in [refusing]. */
class FakeDevice(val steps: MutableList<String> = mutableListOf()) : DeviceControls {
    var owner = true
    var sensors = true
    var batteryExempt = true
    var browser = true
    var apps = setOf("org.example.game")
    var otherBrowsers = emptySet<String>()
    val suspended = linkedSetOf<String>()
    var browserVersion: String? = "159"
    var noticeVisible = true
    var lockScreenNotice = false

    /** Names of steps that fail: a restriction, a permission, or the words below. */
    val refusing = mutableSetOf<String>()
    val restrictions = linkedSetOf<String>()
    val permissions = linkedSetOf<String>()
    val settings = mutableMapOf<String, Map<String, Any>>()
    private val switches = mutableMapOf<String, Boolean>()

    private fun attempt(name: String, change: () -> Unit): Boolean {
        steps += name
        val ok = name.removePrefix("-").removePrefix("+") !in refusing
        if (ok) change()
        return ok
    }

    override fun isDeviceOwner() = owner
    override fun canGrantSensors() = sensors
    override fun grant(permission: String) = attempt("+$permission") { permissions += permission }
    override fun ungrant(permission: String) = attempt("-$permission") { permissions -= permission }
    override fun turnLocationOn() = attempt("+location") { switches["location"] = true }
    override fun turnAutomaticTimeOn() = attempt("+automatic time") { switches["time"] = true }
    override fun blockUninstall(blocked: Boolean) = attempt(sign(blocked) + "uninstall block") { switches["uninstall"] = blocked }
    override fun blockForceStop(blocked: Boolean) = attempt(sign(blocked) + "force stop block") { switches["stop"] = blocked }
    override fun hasRestriction(restriction: String) = restriction in restrictions

    override fun setRestriction(restriction: String, on: Boolean) = attempt(sign(on) + restriction) {
        if (on) restrictions += restriction else restrictions -= restriction
    }

    override fun turnPrivateDnsOff() = attempt("-private dns") {}
    override fun resetPrivateDns() = attempt("+private dns") {}
    override fun isInstalled(packageName: String) = if (packageName == BrowserPolicy.VANADIUM) browser else packageName in apps
    override fun installedApps() = apps

    override fun setAppSettings(packageName: String, settings: Map<String, Any>) = attempt(sign(settings.isNotEmpty()) + packageName) {
        if (settings.isEmpty()) this.settings -= packageName else this.settings[packageName] = settings
    }

    override fun browsers() = otherBrowsers

    override fun setSuspended(packageName: String, on: Boolean) = attempt(sign(on) + "suspend " + packageName) {
        if (on) suspended += packageName else suspended -= packageName
    }

    override fun versionOf(packageName: String) = browserVersion.takeIf { isInstalled(packageName) }

    override fun setLockScreenNotice(on: Boolean) = attempt(sign(on) + "lock screen notice") { lockScreenNotice = on }

    override fun isManagedNoticeVisible() = noticeVisible

    override fun isExemptFromBatterySaving() = batteryExempt

    override fun clearDeviceOwner() = attempt("-device owner") {
        owner = false
        restrictions.clear()
    }

    private fun sign(on: Boolean) = if (on) "+" else "-"
}

class FakeAlarm : PolicyAlarm {
    var at: Long? = null
    var allowed = true

    override fun set(at: Long): Boolean {
        this.at = at
        return allowed
    }

    override fun cancel() {
        at = null
    }
}
