package io.github.pbassill.homeward.alert

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.recording.EvidenceButtons
import io.github.pbassill.homeward.alert.recording.RecordingView
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.parent.CrashGuard
import io.github.pbassill.homeward.parent.Guarded
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.parent.agoText
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.peerName
import io.github.pbassill.homeward.parent.place.FamilyMap
import io.github.pbassill.homeward.parent.place.MapPlace
import io.github.pbassill.homeward.parent.place.PlaceTabs
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle
import kotlinx.coroutines.launch
import kotlin.math.abs

private val sosRed = Color(0xFFB3261E)
private val drillBlue = Color(0xFF1F4E79)
private const val CLOCKS_DISAGREE_MILLIS = 2 * 60_000L

/**
 * One SOS. Until it is acknowledged the screen holds only words and buttons: the map and the player, which
 * run other people's native code, are not started while the siren still depends on this process.
 */
@Composable
fun AlertScreen(alert: Alert, others: List<Alert>, cannotDial: Boolean, onSwitch: (Alert) -> Unit, onClose: () -> Unit) {
    val graph = LocalGraph.current
    val parts = parentParts()
    val family by graph.family.info.collectAsStateWithLifecycle()
    val seen by parts.alerts.seen.collectAsStateWithLifecycle()
    val now by rememberNow()
    val child = peerName(family?.peer(alert.child))
    val acknowledged = alert.key in seen || family?.self?.id in alert.seenBy
    fun acknowledge() {
        if (alert.isActive && !acknowledged) graph.scope.launch { parts.alerts.acknowledge(alert) }
    }

    Page(stringResource(if (alert.drill) R.string.alert_title_drill else R.string.alert_title_sos, child)) {
        Banner(alert, now)
        if (alert.isActive && !acknowledged) BigButton(stringResource(R.string.alert_acknowledge), alert.drill, ::acknowledge)
        others.forEach { other ->
            val name = peerName(family?.peer(other.child))
            Notice(stringResource(if (other.drill) R.string.alert_notice_drill else R.string.alert_notice_sos, name), NoticeKind.PROBLEM)
            // The one on screen is answered first: the siren is about that one.
            if (acknowledged || !alert.isActive) SecondaryButton(stringResource(R.string.alert_switch, name), { onSwitch(other) })
        }
        Place(alert)
        CallForHelp(alert, child, cannotDial, onDial = ::acknowledge)
        WhoHasSeen(alert, acknowledged)
        if (acknowledged || !alert.isActive) {
            Map(alert)
            SectionTitle(stringResource(R.string.alert_recording_title))
            Guarded(parts.crashGuard, CrashGuard.PLAYER, stringResource(R.string.alert_player_stopped)) {
                RecordingView(alert.sosId, alert.child, isLive = alert.isActive)
            }
            EvidenceButtons(alert.sosId, alert.child, alert)
            if (alert.isActive) EndSos(alert, child)
        }
        SecondaryButton(stringResource(R.string.alert_close), onClose)
    }
}

/** An alert opened inside the app, from the home screen or the history. [key] is [Alert.key]. */
@Composable
fun AlertDetail(key: String?, onClose: () -> Unit) {
    val alerts by parentParts().alerts.alerts.collectAsStateWithLifecycle()
    var other by remember(key) { mutableStateOf<String?>(null) }
    val alert = alerts.firstOrNull { it.key == (other ?: key) }
    if (alert == null) {
        Page(stringResource(R.string.alert_detail_title)) { Body(stringResource(R.string.alert_unknown)) }
    } else {
        val others = alerts.filter { it.isActive && it.key != alert.key }
        AlertScreen(alert, others, cannotDial = false, onSwitch = { other = it.key }, onClose = onClose)
    }
}

@Composable
private fun Banner(alert: Alert, now: Long) {
    val colour = if (alert.drill) drillBlue else sosRed
    Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.medium, colour, Color.White) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            val heading = when {
                !alert.isActive -> R.string.alert_banner_over
                alert.drill -> R.string.alert_banner_drill
                else -> R.string.alert_banner_sos
            }
            Text(stringResource(heading), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            if (alert.drill) Text(stringResource(R.string.alert_drill_text))
            val began = alert.startedAt
            if (began == null) {
                Text(stringResource(R.string.alert_start_missing))
                Text(stringResource(R.string.alert_received, Times.at(alert.receivedAt, now)))
            } else {
                Text(stringResource(R.string.alert_started, Times.at(began, now), agoText(began, now)))
                if (abs(began - alert.receivedAt) > CLOCKS_DISAGREE_MILLIS) {
                    Text(stringResource(R.string.alert_clock, Times.at(alert.receivedAt, now)))
                }
            }
            alert.safeAt?.let { Text(stringResource(R.string.alert_safe, Times.at(it, now))) }
            alert.endedAt?.let { Text(stringResource(R.string.alert_ended, Times.at(it, now))) }
        }
    }
}

@Composable
internal fun BigButton(text: String, drill: Boolean, onClick: () -> Unit) {
    val colours = ButtonDefaults.buttonColors(containerColor = if (drill) drillBlue else sosRed, contentColor = Color.White)
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 88.dp), colors = colours) {
        Text(text, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun Place(alert: Alert) {
    val states by LocalGraph.current.peerStates.states.collectAsStateWithLifecycle()
    SectionTitle(stringResource(R.string.parent_place))
    val now = alert.latestLocation
    val before = states[alert.child]?.location
    when {
        now != null -> {
            PlaceTabs(now)
            Fact(stringResource(R.string.parent_battery), stringResource(R.string.parent_percent, now.battery))
        }
        before != null -> {
            Notice(stringResource(R.string.alert_place_before), NoticeKind.PROBLEM)
            PlaceTabs(before)
        }
        else -> Notice(stringResource(R.string.alert_no_place), NoticeKind.PROBLEM)
    }
}

@Composable
private fun Map(alert: Alert) {
    val loc = alert.latestLocation ?: return
    SectionTitle(stringResource(R.string.alert_map))
    Guarded(parentParts().crashGuard, CrashGuard.MAP, stringResource(R.string.parent_map_stopped)) {
        FamilyMap(listOf(MapPlace(alert.child, loc, 0xFFB3261E.toInt())), alert.child)
    }
}

/**
 * What to say comes first, because the operator will otherwise take the caller's own place for the child's. The
 * words do not repeat the place: it is in the tabs above, where only one kind may be shown at a time.
 */
@Composable
private fun CallForHelp(alert: Alert, child: String, cannotDial: Boolean, onDial: () -> Unit) {
    val activity = LocalActivity.current
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.alert_call_title))
    if (alert.drill) {
        // Nobody may ring 999 by practising.
        Notice(stringResource(R.string.alert_call_drill))
        return
    }
    Body(stringResource(R.string.alert_script_intro))
    Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.medium, MaterialTheme.colorScheme.surfaceVariant) {
        Text(stringResource(R.string.alert_script, child), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
    }
    BigButton(stringResource(R.string.alert_dial), drill = false) {
        // The siren must not sound over the call.
        onDial()
        whenUnlocked(activity, evenIfUnsure = true) { failed = !Dialler.open(activity ?: context) }
    }
    Body(stringResource(R.string.alert_dial_text))
    if (failed || cannotDial) Notice(stringResource(R.string.alert_dial_failed), NoticeKind.PROBLEM)
}

@Composable
private fun WhoHasSeen(alert: Alert, acknowledged: Boolean) {
    val family by LocalGraph.current.family.info.collectAsStateWithLifecycle()
    val parents = family?.parents.orEmpty()
    SectionTitle(stringResource(R.string.alert_seen_title))
    parents.forEach { parent ->
        val mine = parent.id == family?.self?.id
        val seen = parent.id in alert.seenBy || (mine && acknowledged)
        val name = if (mine) stringResource(R.string.alert_seen_you) else peerName(parent)
        Fact(name, stringResource(if (seen) R.string.alert_seen else R.string.alert_not_seen))
    }
    if (parents.size == 1) Body(stringResource(R.string.alert_only_parent))
}
