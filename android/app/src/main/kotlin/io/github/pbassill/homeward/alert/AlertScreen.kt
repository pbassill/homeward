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
import io.github.pbassill.homeward.contract.DISAGREE_MILLIS
import io.github.pbassill.homeward.contract.joinedAfter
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
    val fromBefore = family.joinedAfter(alert)
    val seenHere = alert.key in seen || family?.self?.id in alert.seenBy
    val acknowledged = seenHere || fromBefore
    val states by graph.peerStates.states.collectAsStateWithLifecycle()
    val ahead by graph.link.clockAhead.collectAsStateWithLifecycle()
    val where = Whereabouts.of(alert, states[alert.child], relayNow = now - ahead)
    fun acknowledge() {
        if (alert.isActive && !acknowledged) graph.scope.launch { parts.alerts.acknowledge(alert) }
    }

    Page(stringResource(if (alert.drill) R.string.alert_title_drill else R.string.alert_title_sos, child)) {
        Banner(alert, now)
        if (fromBefore) Notice(stringResource(R.string.alert_from_before), NoticeKind.PROBLEM)
        if (!alert.isActive) Stopped(alert, child, now)
        if (alert.isActive && !acknowledged) BigButton(stringResource(R.string.alert_acknowledge), alert.drill, ::acknowledge)
        others.forEach { other ->
            val name = peerName(family?.peer(other.child))
            Notice(stringResource(if (other.drill) R.string.alert_notice_drill else R.string.alert_notice_sos, name), NoticeKind.PROBLEM)
            // The one on screen is answered first: the siren is about that one.
            if (acknowledged || !alert.isActive) SecondaryButton(stringResource(R.string.alert_switch, name), { onSwitch(other) })
        }
        Place(where)
        CallForHelp(alert, child, where, now, cannotDial, onDial = ::acknowledge)
        WhoHasSeen(alert, seenHere)
        if (acknowledged || !alert.isActive) {
            Map(alert, child, where)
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
                !alert.isActive && alert.endedBy == alert.child -> R.string.alert_banner_over_itself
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
                if (abs(began - alert.receivedAt) > DISAGREE_MILLIS) {
                    Text(stringResource(R.string.alert_clock, Times.at(alert.receivedAt, now)))
                }
            }
            alert.safeAt?.let { heard ->
                // "I'm OK" from an hour ago says nothing about now, so the moment it was pressed comes first.
                val pressed = alert.safeSentAt ?: heard
                val late = abs(heard - pressed) > DISAGREE_MILLIS
                if (late) Text(stringResource(R.string.alert_safe_late, Times.at(pressed, now), Times.at(heard, now)))
                else Text(stringResource(R.string.alert_safe, Times.at(pressed, now)))
            }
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
private fun Place(where: Whereabouts?) {
    SectionTitle(stringResource(R.string.parent_place))
    when (where?.freshness) {
        null -> return Notice(stringResource(R.string.alert_no_place), NoticeKind.PROBLEM)
        Freshness.BEFORE -> Notice(stringResource(R.string.alert_place_before), NoticeKind.PROBLEM)
        Freshness.OLD -> Notice(stringResource(R.string.alert_place_old), NoticeKind.PROBLEM)
        Freshness.NOW -> Unit
    }
    PlaceTabs(where.sighting)
    Fact(stringResource(R.string.parent_battery), stringResource(R.string.parent_percent, where.sighting.loc.battery))
}

@Composable
private fun Map(alert: Alert, child: String, where: Whereabouts?) {
    val place = where ?: return
    val live = alert.isActive && place.freshness == Freshness.NOW
    SectionTitle(stringResource(if (live) R.string.alert_map else R.string.alert_map_last))
    Guarded(parentParts().crashGuard, CrashGuard.MAP, stringResource(R.string.parent_map_stopped)) {
        FamilyMap(listOf(MapPlace(alert.child, child, place.sighting.loc, 0xFFB3261E.toInt())), alert.child)
    }
}

/**
 * What to say comes first, because the operator will otherwise take the caller's own place for the child's. It says
 * only what this phone knows at this moment. The words do not repeat the place: it is in the tabs above, where only
 * one kind may be shown at a time.
 */
@Composable
private fun CallForHelp(alert: Alert, child: String, where: Whereabouts?, now: Long, cannotDial: Boolean, onDial: () -> Unit) {
    val activity = LocalActivity.current
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.alert_call_title))
    if (alert.drill) {
        // Nobody may ring 999 by practising.
        Notice(stringResource(R.string.alert_call_drill))
        return
    }
    if (alert.isActive) {
        Body(stringResource(R.string.alert_script_intro))
        Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.medium, MaterialTheme.colorScheme.surfaceVariant) {
            Text(script(child, where, now), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
        }
    } else {
        // There is nothing true that could be put in the parent's mouth about an SOS that is over.
        Body(stringResource(R.string.alert_script_over))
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
private fun script(child: String, where: Whereabouts?, now: Long): String {
    val at = where?.sighting?.loc?.at
    return when (where?.freshness) {
        null -> stringResource(R.string.alert_script_nowhere, child)
        Freshness.NOW -> stringResource(R.string.alert_script, child)
        Freshness.OLD -> stringResource(R.string.alert_script_old, child, Times.at(checkNotNull(at), now))
        Freshness.BEFORE -> stringResource(R.string.alert_script_before, child, Times.at(checkNotNull(at), now))
    }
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
