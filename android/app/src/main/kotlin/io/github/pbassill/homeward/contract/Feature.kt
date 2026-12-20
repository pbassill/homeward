package io.github.pbassill.homeward.contract

import android.app.Notification
import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Role
import kotlinx.coroutines.CoroutineScope

/** Everything the app shares. Reach it with `context.graph`, or with `LocalGraph.current` in a screen. */
interface Graph {
    val scope: CoroutineScope
    val clock: Clock
    val family: Family
    val link: Link
    val messages: MessageHistory
    val alerts: AlertHistory
    val peerStates: PeerStates
    val mediaUpload: MediaUpload
    val mediaDownload: MediaDownload
    val sosState: SosState
    val stores: Stores
    val problems: Problems
    val pairing: Pairing
    val ownership: DeviceOwnership
    val guard: Guard
    val location: LocationControl

    /** For features' own use. Nothing in it is part of the contract between them. */
    val shared: Shared
}

/** The application class. */
interface GraphOwner {
    val graph: Graph
}

val Context.graph: Graph get() = (applicationContext as GraphOwner).graph

enum class StartReason { BOOT_LOCKED, BOOT, UPDATED }

/**
 * One team's part of the app. Each team edits its own implementation and its own files; nothing here
 * needs a change to a shared file. Functions are called once each, before any activity or service runs.
 */
interface Feature {
    val screens: List<Screen> get() = emptyList()

    fun handlers(graph: Graph): Map<PayloadType, PayloadHandler> = emptyMap()

    /**
     * Buttons for the notification that is always showing. Each must open an activity: nothing may start
     * the camera or microphone from a notification.
     */
    fun notificationActions(context: Context, graph: Graph): List<Notification.Action> = emptyList()

    /** The process has started, perhaps before the first unlock. Must return quickly. */
    fun onProcessStart(context: Context, graph: Graph) {}

    /** The phone has booted or the app was updated. Foreground services may be started from here. */
    fun onStart(context: Context, graph: Graph, reason: StartReason) {}

    /** The phone has been unlocked for the first time since it booted, or was already unlocked. */
    fun onUnlocked(context: Context, graph: Graph) {}
}

enum class Placement {
    /** The first thing the role sees. The first registered one wins. */
    HOME,

    /** Beside home in the bar at the bottom. */
    TAB,

    /** Reached only by [Navigator.open]. */
    DETAIL,
}

/** @property route unique across the app. Begin it with the feature's name. */
class Screen(
    val route: String,
    @param:StringRes val title: Int,
    val placement: Placement,
    val roles: Set<Role>,
    @param:DrawableRes val icon: Int? = null,
    val order: Int = 0,
    val content: @Composable (Navigator) -> Unit,
)

interface Navigator {
    /** The argument given to [open] for the current screen. */
    val argument: String?

    fun open(route: String, argument: String? = null)

    fun back()
}

/** The time by the relay's clock. Use it to judge how old something is that the relay gave a time to. */
fun Graph.relayNow(): Long = clock.now() - link.clockAhead.value
