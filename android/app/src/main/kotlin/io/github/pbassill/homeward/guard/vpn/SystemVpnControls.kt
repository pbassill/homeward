package io.github.pbassill.homeward.guard.vpn

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.guard.AdminReceiver
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** [VpnControls] on a real phone: Android's always-on setting, and [HomewardVpnService]. */
class SystemVpnControls(context: Context, private val answers: DnsAnswers) : VpnControls {
    private val policy = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, AdminReceiver::class.java)
    private val self = context.packageName
    private val packages = context.packageManager

    override fun alwaysOn(): AlwaysOn = read()?.let { (name, lockdown) -> AlwaysOn(name == self, lockdown) }
        ?: AlwaysOn(ours = false, lockdown = false)

    override fun setAlwaysOn(lockdown: Boolean) = change(self, lockdown)

    override fun turnAlwaysOnOff(): Boolean {
        change(null, lockdown = false)
        return read() == (null to false)
    }

    override suspend fun awaitService(): Boolean =
        withTimeoutOrNull(START_MILLIS) { HomewardVpnService.running.first { it != null } } != null

    override fun tunnel(): TunnelMode? = HomewardVpnService.running.value?.mode

    override fun establish(mode: TunnelMode): Boolean =
        HomewardVpnService.running.value?.establish(TunnelSpec.of(mode, self), mode, answers) ?: false

    override fun closeTunnel() {
        HomewardVpnService.running.value?.run {
            closeTunnel()
            stopSelf()
        }
    }

    /** The always-on package and whether lockdown is on, or null if Android would not say. */
    private fun read(): Pair<String?, Boolean>? = try {
        policy.getAlwaysOnVpnPackage(admin) to policy.isAlwaysOnVpnLockdownEnabled(admin)
    } catch (e: RuntimeException) {
        Logs.warn("could not read the always-on VPN", e)
        null
    }

    /**
     * The same apps go round a lockdown as are left out of the tunnel. Our own always does, and must not be named.
     * Android refuses the whole call if it is given an app that is not there.
     */
    private fun mayGoRound(): Set<String> =
        TunnelSpec.of(TunnelMode.BLOCK, self).excluded.filterTo(HashSet()) { it != self && isInstalled(it) }

    private fun isInstalled(packageName: String): Boolean = try {
        packages.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0)).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun change(packageName: String?, lockdown: Boolean) {
        try {
            policy.setAlwaysOnVpnPackage(admin, packageName, lockdown, if (packageName == null) emptySet() else mayGoRound())
        } catch (e: PackageManager.NameNotFoundException) {
            Logs.warn("could not set the always-on VPN", e)
        } catch (e: RuntimeException) {
            Logs.warn("could not set the always-on VPN", e)
        }
    }

    private companion object {
        const val START_MILLIS = 8_000L
    }
}
