package io.github.pbassill.homeward.pairing

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.child.ChildFeature
import io.github.pbassill.homeward.contract.FamilyChange
import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Notices
import io.github.pbassill.homeward.contract.byItself
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.MainActivity
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** What this phone has to tell: everything to a parent, and to a child who else can now see where they are. */
fun FamilyInfo.changesToShow(): List<FamilyChange> =
    if (self.role == Role.PARENT) changes else changes.filter { it.added && it.phone.role == Role.PARENT }

/** "Parent 3 was added as a parent by Parent 1, at 12:00." */
fun changeText(resources: Resources, change: FamilyChange, now: Long): String {
    fun nameOf(peer: Peer) = peer.name ?: resources.getString(R.string.name_unknown)
    val text = when {
        !change.added -> R.string.family_change_removed
        change.phone.role == Role.PARENT -> R.string.family_change_parent
        else -> R.string.family_change_child
    }
    return resources.getString(text, nameOf(change.phone), nameOf(change.by), Times.at(change.at, now))
}

/** Stays until somebody says that they have seen it. [onPhones] leads to where a phone can be removed. */
@Composable
fun FamilyChanges(onPhones: (() -> Unit)? = null) {
    val graph = LocalGraph.current
    val family by graph.family.info.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val changes = family?.changesToShow().orEmpty()
    if (changes.isEmpty()) return
    val isParent = family?.self?.role == Role.PARENT
    val lines = changes.map { changeText(LocalResources.current, it, graph.clock.now()) }
    val advice = if (isParent) "\n" + stringResource(R.string.family_change_advice) else ""
    Notice(lines.joinToString("\n") + advice, if (isParent) NoticeKind.PROBLEM else NoticeKind.INFORMATION)
    if (onPhones != null && isParent) SecondaryButton(stringResource(R.string.family_change_phones), onPhones)
    SecondaryButton(stringResource(R.string.family_change_seen), { scope.launch { graph.family.acknowledge(changes) } })
}

/** The same as a notification, because a phone that should not be there is no use in a list that nobody opens. */
class FamilyChangeNotices(private val app: Context, private val graph: Graph) {
    private val manager = app.getSystemService(NotificationManager::class.java)
    private var shown = emptySet<String>()

    /** Never returns. Says nothing on a child's phone during an SOS. */
    suspend fun run() = combine(graph.family.info, graph.sosState.active) { info, sos -> info to (sos != null) }
        .distinctUntilChanged()
        .collect { (info, inSos) ->
            if (inSos) return@collect
            try {
                show(info)
            } catch (e: RuntimeException) {
                Logs.warn("a change of the family could not be shown", e)
            }
        }

    private fun show(info: FamilyInfo?) {
        val changes = info?.changesToShow().orEmpty().associateBy { "${it.phone.id}:${it.added}:${it.at}" }
        (shown - changes.keys).forEach { manager.cancel(it, Notices.FAMILY) }
        shown = changes.keys.toSet()
        if (info == null || changes.isEmpty()) return
        val isParent = info.self.role == Role.PARENT
        val importance = if (isParent) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT
        manager.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.family_change_channel), importance))
        val open = PendingIntent.getActivity(
            app, CHANNEL.hashCode(), MainActivity.intent(app, if (isParent) FAMILY_ROUTE else ChildFeature.HOME), PendingIntent.FLAG_IMMUTABLE,
        )
        for ((key, change) in changes) {
            val text = changeText(app.resources, change, graph.clock.now())
            val notice = Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_notice)
                .setContentTitle(app.getString(R.string.family_change_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setWhen(change.at)
                .setShowWhen(true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .byItself(key)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .build()
            manager.notify(key, Notices.FAMILY, notice)
        }
    }

    private companion object {
        const val CHANNEL = "family-changes"
        const val FAMILY_ROUTE = "family"
    }
}
