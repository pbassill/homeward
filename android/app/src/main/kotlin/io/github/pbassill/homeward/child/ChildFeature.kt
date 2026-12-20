package io.github.pbassill.homeward.child

import android.app.Notification
import android.content.Context
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Feature
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.PayloadHandler
import io.github.pbassill.homeward.contract.Placement
import io.github.pbassill.homeward.contract.Screen
import io.github.pbassill.homeward.contract.StartReason
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.location.ChildLocation
import io.github.pbassill.homeward.location.SystemFixes
import io.github.pbassill.homeward.sos.Sos
import io.github.pbassill.homeward.sos.SosEntries
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Registration for `sos/`, `location/` and `child/`. The child team owns this file. */
object ChildFeature : Feature {
    const val HOME = "child-home"
    const val MESSAGES = "child-messages"

    override val screens = listOf(
        Screen(HOME, R.string.child_title, Placement.HOME, setOf(Role.CHILD)) { ChildHome(it) },
        Screen(MESSAGES, R.string.child_old_messages, Placement.DETAIL, setOf(Role.CHILD)) { OldMessages() },
    )

    /** Called once, when something first asks for `graph.location`. */
    fun createLocation(context: Context, graph: Graph): LocationControl = ChildLocation(
        SystemFixes(context), graph.family, graph.link, graph.clock, graph.problems, graph.scope, graph.stores,
        graph.guard.health.map { it.released },
    ).also { it.start() }

    /** Nothing here, or anywhere, starts an SOS because of a message. */
    override fun handlers(graph: Graph): Map<PayloadType, PayloadHandler> = mapOf(
        PayloadType.SOS_END to onChild(graph) {
            parts(graph).sos.onEnd(it)
            // Every time, because a parent asks again when the answer did not reach it.
            parts(graph).status.answer()
        },
        PayloadType.WATCH to onChild(graph) { (graph.location as? ChildLocation)?.onWatch(it) },
        PayloadType.POLICY to onChild(graph) {
            parts(graph).rules.onPolicy(it)
            parts(graph).sos.onPolicy(it)
        },
        PayloadType.BROADCAST to onChild(graph) { parts(graph).notices.onBroadcast(it) },
    )

    private fun onChild(graph: Graph, handler: PayloadHandler) = PayloadHandler {
        if (graph.family.info.value?.self?.role == Role.CHILD) handler.handle(it)
    }

    override fun notificationActions(context: Context, graph: Graph): List<Notification.Action> =
        if (graph.family.info.value?.self?.role == Role.CHILD) listOf(SosEntries.notificationAction(context)) else emptyList()

    override fun onProcessStart(context: Context, graph: Graph) {
        val parts = graph.shared.once(Parts::class.java) { Parts(context, graph) }
        // First, so that nothing below can keep an SOS from going on.
        parts.sos.onProcessStart()
        // Creating it starts it.
        graph.location
        parts.notices.start()
        parts.status.start()
        parts.saver.start()
        graph.scope.launch {
            graph.family.info.filterNotNull().map { it.self.role == Role.CHILD }.distinctUntilChanged()
                .collect { SosEntries.offer(context, onChildPhone = it) }
        }
    }

    override fun onStart(context: Context, graph: Graph, reason: StartReason) = parts(graph).sos.engine.resume()

    private class Parts(context: Context, graph: Graph) {
        val sos = Sos.of(context, graph)
        val rules = ChildRules(graph.stores)
        val notices = MessageNotices(context, graph)
        val status = StatusReporter(context, graph)
        val saver = BatterySaverWatch(context, graph.problems)
    }

    private fun parts(graph: Graph): Parts = checkNotNull(graph.shared.find(Parts::class.java)) { "the process has not started" }
}
