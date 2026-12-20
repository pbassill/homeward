package io.github.pbassill.homeward.guard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.ApplyResult
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Guard
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Placement
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.contract.StartReason
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.guard.device.SystemDeviceControls
import io.github.pbassill.homeward.guard.dns.DnsCache
import io.github.pbassill.homeward.guard.dns.DnsFilter
import io.github.pbassill.homeward.guard.dns.DohUpstream
import io.github.pbassill.homeward.guard.dns.Resolver
import io.github.pbassill.homeward.guard.dns.ResolverHealth
import io.github.pbassill.homeward.guard.ui.BrowserCheckScreen
import io.github.pbassill.homeward.guard.ui.GuardRoutes
import io.github.pbassill.homeward.guard.ui.LockDownScreen
import io.github.pbassill.homeward.guard.ui.ManualSettingsScreen
import io.github.pbassill.homeward.guard.ui.ParentsScreen
import io.github.pbassill.homeward.guard.ui.RecoveryScreen
import io.github.pbassill.homeward.guard.ui.ReleaseScreen
import io.github.pbassill.homeward.guard.vpn.SystemVpnControls
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/** Registration for `guard/`. The guard team owns this file. */
object GuardFeature : Feature {
    private val child = setOf(Role.CHILD)

    override val screens = listOf(
        Screen(GuardRoutes.PARENTS, R.string.guard_parents_title, Placement.TAB, child, R.drawable.ic_guard, order = 80) { ParentsScreen(it) },
        Screen(GuardRoutes.RECOVERY, R.string.guard_recovery_title, Placement.DETAIL, child) { RecoveryScreen(it) },
        Screen(GuardRoutes.MANUAL, R.string.guard_manual_title, Placement.DETAIL, child) { ManualSettingsScreen() },
        Screen(GuardRoutes.BROWSER, R.string.guard_browser_title, Placement.DETAIL, child) { BrowserCheckScreen(it) },
        Screen(GuardRoutes.LOCK_DOWN, R.string.guard_lockdown_title, Placement.DETAIL, child) { LockDownScreen(it) },
        Screen(GuardRoutes.RELEASE, R.string.guard_release_title, Placement.DETAIL, child) { ReleaseScreen() },
    )

    /** Called once, when something first asks for `graph.guard`. */
    fun create(context: Context, graph: Graph): Guard {
        lateinit var controller: GuardController
        val health = ResolverHealth({ hasInternet(context) }) { controller.onResolver(it) }
        val upstream = DohUpstream(Resolver.family, graph.clock::elapsed, onHealth = health::record)
        val filter = DnsFilter(graph.scope, { controller.dnsRules }, upstream, DnsCache(graph.clock::elapsed))
        controller = GuardController(
            family = graph.family,
            clock = graph.clock,
            problems = graph.problems,
            store = graph.stores.open("guard-state", StoreArea.DEVICE, GuardState.serializer(), GuardState()),
            device = SystemDeviceControls(context, graph.ownership),
            vpn = SystemVpnControls(context, filter),
            alarm = SystemPolicyAlarm(context),
        )
        return controller
    }

    /** If the policy could not be saved or applied this throws, so that the message is kept and tried again. */
    override fun handlers(graph: Graph) = mapOf(
        PayloadType.POLICY to PayloadHandler { incoming ->
            val policy = (incoming.payload as Payload.SetPolicy).policy
            if (graph.guard.apply(policy) == ApplyResult.FAILED) throw IOException("the policy was not applied")
        },
    )

    override fun onProcessStart(context: Context, graph: Graph) {
        watchPackages(context, graph)
        graph.scope.launch {
            // Runs at once, and again when a phone has just been paired. The guard itself knows whether this is a child's.
            graph.family.info.map { it?.self?.role }.distinctUntilChanged().collect { graph.guard.recheck() }
        }
        graph.scope.launch {
            // In case an alarm is late or lost. It costs nothing while the phone sleeps.
            while (isActive) {
                delay(LOOK_MILLIS)
                (graph.guard as? GuardController)?.onTime()
            }
        }
    }

    override fun onStart(context: Context, graph: Graph, reason: StartReason) = recheck(graph)

    override fun onUnlocked(context: Context, graph: Graph) = recheck(graph)

    /** Looks at the clock and the rules, and does what they ask for. */
    fun look(graph: Graph, afterMillis: Long = 0): Job = graph.scope.launch {
        delay(afterMillis)
        (graph.guard as? GuardController)?.onTime()
    }

    private fun recheck(graph: Graph) {
        graph.scope.launch { graph.guard.recheck() }
    }

    /** An app that has just been installed needs the website rules too. */
    private fun watchPackages(context: Context, graph: Graph) {
        val changes = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply {
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = recheck(graph)
        }
        try {
            context.registerReceiver(receiver, changes, Context.RECEIVER_NOT_EXPORTED)
        } catch (e: RuntimeException) {
            Logs.warn("could not watch for new apps", e)
        }
    }

    private fun hasInternet(context: Context): Boolean {
        val networks = context.getSystemService(ConnectivityManager::class.java)
        return networks.getNetworkCapabilities(networks.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private const val LOOK_MILLIS = 15 * 60_000L
}
