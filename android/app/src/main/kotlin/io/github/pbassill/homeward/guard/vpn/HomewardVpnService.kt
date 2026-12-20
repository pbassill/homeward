package io.github.pbassill.homeward.guard.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.guard.GuardFeature
import io.github.pbassill.homeward.ui.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the tunnel. Android starts it, because it is the always-on VPN, and the guard then tells it which
 * tunnel to put up. It decides nothing. An SOS does not depend on it: our own app is outside the tunnel.
 */
class HomewardVpnService : VpnService() {
    private var session: TunnelSession? = null

    val mode: TunnelMode? get() = synchronized(this) { session?.mode }

    override fun onCreate() {
        super.onCreate()
        current.value = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        GuardFeature.look(graph)
        return START_STICKY
    }

    /** Another VPN has taken over, or somebody has turned ours off. The guard puts it back. */
    override fun onRevoke() {
        Logs.warn("the VPN was turned off")
        closeTunnel()
        super.onRevoke()
        GuardFeature.look(graph, RETRY_MILLIS)
    }

    override fun onDestroy() {
        current.compareAndSet(this, null)
        closeTunnel()
        super.onDestroy()
    }

    /** The new tunnel is up before the old one goes, so that nothing slips out between them. */
    fun establish(spec: TunnelSpec, mode: TunnelMode, answers: DnsAnswers): Boolean {
        val tunnel = open(spec) ?: return false
        val next = try {
            TunnelSession(mode, tunnel, answers, spec.mtu, SystemClock::elapsedRealtime, ::onTunnelFailed)
        } catch (e: ErrnoException) {
            Logs.warn("could not read the tunnel", e)
            tunnel.close()
            return false
        }
        val old = synchronized(this) { session.also { session = next } }
        next.start()
        old?.close()
        goForeground()
        return true
    }

    fun closeTunnel() {
        synchronized(this) { session.also { session = null } }?.close()
    }

    private fun onTunnelFailed(failed: TunnelSession) {
        synchronized(this) { if (session === failed) session = null }
        GuardFeature.look(graph, RETRY_MILLIS)
    }

    /** Null if Android refused. It is never opened without leaving our own app out of it. */
    private fun open(spec: TunnelSpec): ParcelFileDescriptor? = try {
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(spec.mtu)
            .setMetered(false)
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
            .setConfigureIntent(openApp())
        spec.excluded.forEach { builder.leaveOut(it) }
        spec.addresses.forEach { builder.addAddress(it.address, it.prefix) }
        spec.dnsServers.forEach(builder::addDnsServer)
        spec.routes.forEach { builder.addRoute(it.address, it.prefix) }
        builder.establish().also { if (it == null) Logs.warn("the tunnel is not permitted") }
    } catch (e: PackageManager.NameNotFoundException) {
        Logs.warn("could not open the tunnel", e)
        null
    } catch (e: RuntimeException) {
        Logs.warn("could not open the tunnel", e)
        null
    }

    /** Any other app than our own may be missing from this phone. */
    private fun Builder.leaveOut(app: String) {
        try {
            addDisallowedApplication(app)
        } catch (e: PackageManager.NameNotFoundException) {
            if (app == packageName) throw e
        }
    }

    private fun goForeground() {
        try {
            startForeground(Notices.GUARD.first, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
        } catch (e: IllegalStateException) {
            // The tunnel works all the same for as long as this process lives, and Android starts it again after that.
            Logs.warn("the VPN could not run in the foreground", e)
        } catch (e: SecurityException) {
            Logs.warn("the VPN could not run in the foreground", e)
        }
    }

    private fun notice(): Notification {
        val channel = NotificationChannel(CHANNEL, getString(R.string.guard_channel), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val text = when (mode) {
            TunnelMode.FILTER -> R.string.guard_notice_on
            TunnelMode.BLOCK -> R.string.guard_notice_off
            null -> R.string.guard_notice_starting
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_guard)
            .setContentTitle(getString(R.string.guard_notice_title))
            .setContentText(getString(text))
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    private fun openApp(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    companion object {
        private const val CHANNEL = "guard-internet"

        /** So that a tunnel that keeps failing does not keep the phone busy. */
        private const val RETRY_MILLIS = 2_000L
        private val current = MutableStateFlow<HomewardVpnService?>(null)

        /** The service, while it runs. It is always in this process. */
        val running: StateFlow<HomewardVpnService?> = current.asStateFlow()
    }
}
