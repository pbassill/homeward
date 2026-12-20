package io.github.pbassill.homeward.parent

import android.content.Context
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.AlertDetail
import io.github.pbassill.homeward.alert.AlertHistoryScreen
import io.github.pbassill.homeward.alert.recording.RecordingScreen
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Placement
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.parent.internet.InternetScreen
import io.github.pbassill.homeward.parent.internet.NumbersScreen
import io.github.pbassill.homeward.parent.internet.SitesScreen
import io.github.pbassill.homeward.parent.internet.TimesScreen
import io.github.pbassill.homeward.parent.place.MapScreen
import kotlinx.coroutines.launch

/** Registration for `parent/` and `alert/`. The parent team owns this file. */
object ParentFeature : Feature {
    private val parent = setOf(Role.PARENT)
    private var app: Context? = null

    override val screens = listOf(
        Screen(Routes.HOME, R.string.parent_home_tab, Placement.HOME, parent, R.drawable.ic_home) { HomeScreen(it) },
        Screen(Routes.MAP, R.string.parent_map_tab, Placement.TAB, parent, R.drawable.ic_map, order = 10) { MapScreen() },
        Screen(Routes.MESSAGES, R.string.parent_messages_tab, Placement.TAB, parent, R.drawable.ic_message, order = 20) { MessagesScreen() },
        Screen(Routes.INTERNET, R.string.parent_internet_tab, Placement.TAB, parent, R.drawable.ic_internet, order = 30) { InternetScreen(it) },
        Screen(Routes.TIMES, R.string.parent_times_title, Placement.DETAIL, parent) { TimesScreen(it) },
        Screen(Routes.SITES, R.string.parent_sites_title, Placement.DETAIL, parent) { SitesScreen(it) },
        Screen(Routes.NUMBERS, R.string.parent_numbers_title, Placement.DETAIL, parent) { NumbersScreen(it) },
        Screen(Routes.SETTINGS, R.string.parent_settings_title, Placement.DETAIL, parent) { SettingsScreen(it) },
        Screen(Routes.HEALTH, R.string.parent_health_title, Placement.DETAIL, parent) { HealthScreen() },
        Screen(Routes.ALERT, R.string.alert_detail_title, Placement.DETAIL, parent) { AlertDetail(it.argument, it::back) },
        Screen(Routes.HISTORY, R.string.alert_history_title, Placement.DETAIL, parent) { AlertHistoryScreen(it) },
        Screen(Routes.RECORDING, R.string.alert_recording_title, Placement.DETAIL, parent) { RecordingScreen(it.argument) },
    )

    override fun handlers(graph: Graph): Map<PayloadType, PayloadHandler> {
        val sos = PayloadHandler { parts(graph).alerts.onSos(it) }
        return PayloadType.entries.filter { it.isSos }.associateWith { sos } + mapOf(
            PayloadType.BROADCAST to PayloadHandler { parts(graph).messageNotices.onMessage(it) },
            PayloadType.CHECKIN to PayloadHandler { parts(graph).messageNotices.onCheckIn(it) },
            PayloadType.POLICY_COPY to PayloadHandler { onRules(graph, it) },
        )
    }

    private suspend fun onRules(graph: Graph, incoming: Incoming) {
        val policies = parts(graph).policies
        val child = (incoming.payload as Payload.PolicyCopy).child
        fun overruled() = policies.rules.value[child]?.overruled(graph.clock.now()).orEmpty()
        val before = overruled()
        policies.receive(incoming)
        if ((overruled() - before).isNotEmpty()) parts(graph).messageNotices.onOverruled(incoming, child)
    }

    /** The siren watches the saved alerts from here on, whatever becomes of the handlers above. */
    override fun onProcessStart(context: Context, graph: Graph) {
        app = context.applicationContext
        parts(graph).alerts.start()
    }

    override fun onUnlocked(context: Context, graph: Graph) {
        // Also on a phone that is not in a family yet: it may become a parent's.
        graph.scope.launch { ParentsChange(graph, parts(graph).policies).run() }
        graph.scope.launch { SettledWarnings(graph, parts(graph).messageNotices::onSettled).run() }
        if (graph.family.info.value?.self?.role != Role.PARENT) return
        graph.scope.launch {
            try {
                parts(graph).policies.shareAgain()
            } catch (e: IllegalStateException) {
                Logs.warn("rules could not be shared yet", e)
            }
        }
    }

    /** If this throws, the message is held and offered again: better late than lost. */
    private fun parts(graph: Graph): ParentParts = ParentParts.of(checkNotNull(app) { "not started yet" }, graph)
}
