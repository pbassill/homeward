package io.github.pbassill.homeward.alert

import android.text.format.Formatter
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.contract.Recording
import io.github.pbassill.homeward.parent.Routes
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.peerName
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.ConfirmDialog
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle
import kotlinx.coroutines.launch

/** Past alerts, and every recording the relay still holds, including any that no alert mentioned. */
@Composable
fun AlertHistoryScreen(navigator: Navigator) {
    val alerts by parentParts().alerts.alerts.collectAsStateWithLifecycle()
    val now by rememberNow(everyMillis = 30_000)
    Page(stringResource(R.string.alert_history_title)) {
        SectionTitle(stringResource(R.string.alert_history_alerts))
        if (alerts.isEmpty()) Body(stringResource(R.string.alert_history_none))
        alerts.forEach { AlertRow(it, now) { navigator.open(Routes.ALERT, it.key) } }
        SectionTitle(stringResource(R.string.alert_history_recordings))
        Recordings(alerts, now) { navigator.open(Routes.RECORDING, "${it.sosId}:${it.device}") }
    }
}

@Composable
private fun AlertRow(alert: Alert, now: Long, onOpen: () -> Unit) {
    val family by LocalGraph.current.family.info.collectAsStateWithLifecycle()
    val state = when {
        alert.isActive -> R.string.alert_state_active
        alert.drill -> R.string.alert_state_drill
        else -> R.string.alert_state_over
    }
    val name = peerName(family?.peer(alert.child))
    Fact(stringResource(R.string.alert_row, name, Times.at(alert.startedAt ?: alert.receivedAt, now)), stringResource(state))
    SecondaryButton(stringResource(R.string.alert_open), onOpen)
    HorizontalDivider()
}

private sealed interface Deleting {
    data class One(val sosId: String) : Deleting
    data class Phone(val device: String, val recordings: Int) : Deleting
}

@Composable
private fun Recordings(alerts: List<Alert>, now: Long, onOpen: (Recording) -> Unit) {
    val media = LocalGraph.current.mediaDownload
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var recordings by remember { mutableStateOf<List<Recording>?>(null) }
    var trouble by remember { mutableStateOf<LinkException.Reason?>(null) }
    var deleting by remember { mutableStateOf<Deleting?>(null) }
    LaunchedEffect(attempt) {
        try {
            recordings = media.recordings()
            trouble = null
        } catch (e: LinkException) {
            Logs.warn("the recordings could not be listed", e)
            trouble = e.reason
        }
    }

    Body(stringResource(R.string.alert_recordings_text))
    trouble?.let { Notice(stringResource(textFor(it)), NoticeKind.PROBLEM) }
    SecondaryButton(stringResource(R.string.alert_recordings_refresh), { attempt++ })
    val found = recordings ?: return
    if (found.isEmpty()) Body(stringResource(R.string.alert_recordings_none))
    found.groupBy { it.device }.forEach { (device, theirs) ->
        OnePhone(device, theirs.sortedByDescending { it.receivedAt }, alerts, now, onOpen) { deleting = it }
    }
    deleting?.let { what ->
        ConfirmDelete(
            what,
            onConfirm = {
                deleting = null
                scope.launch {
                    trouble = deleteRecordings {
                        when (what) {
                            is Deleting.One -> media.deleteAll(what.sosId)
                            is Deleting.Phone -> media.deleteFrom(what.device)
                        }
                    }
                    if (trouble == null) attempt++
                }
            },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun OnePhone(
    device: String,
    recordings: List<Recording>,
    alerts: List<Alert>,
    now: Long,
    onOpen: (Recording) -> Unit,
    onDelete: (Deleting) -> Unit,
) {
    val context = LocalContext.current
    val family by LocalGraph.current.family.info.collectAsStateWithLifecycle()
    val peer = family?.peer(device)
    val name = if (peer == null) stringResource(R.string.alert_recordings_gone) else peerName(peer)
    SectionTitle(name)
    if (peer == null) Body(stringResource(R.string.alert_recordings_gone_text))
    recordings.forEach { recording ->
        val alert = alerts.firstOrNull { it.sosId == recording.sosId && it.child == device }
        val size = Formatter.formatShortFileSize(context, recording.bytes)
        val count = pluralStringResource(R.plurals.alert_segments, recording.segments, recording.segments)
        Fact(Times.at(recording.receivedAt, now), "$count, $size")
        if (alert == null) Notice(stringResource(R.string.alert_recordings_no_alert), NoticeKind.PROBLEM)
        // Without the phone's key in the family list, its recordings cannot be checked, so they cannot be opened.
        if (peer != null) SecondaryButton(stringResource(R.string.alert_recordings_play), { onOpen(recording) })
        if (alert?.isActive != true) {
            SecondaryButton(stringResource(R.string.alert_delete), { onDelete(Deleting.One(recording.sosId)) }, danger = true)
        }
        HorizontalDivider()
    }
    // Offered only under the list, so that the parent has seen what goes, and never during an SOS.
    if (alerts.none { it.isActive && it.child == device }) {
        val everything = stringResource(R.string.alert_recordings_delete_phone, name)
        SecondaryButton(everything, { onDelete(Deleting.Phone(device, recordings.size)) }, danger = true)
    }
}

@Composable
private fun ConfirmDelete(what: Deleting, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val text = when (what) {
        is Deleting.One -> stringResource(R.string.alert_delete_text)
        is Deleting.Phone -> pluralStringResource(R.plurals.alert_delete_phone_text, what.recordings, what.recordings)
    }
    ConfirmDialog(stringResource(R.string.alert_delete_title), text, stringResource(R.string.alert_delete), onConfirm, onDismiss)
}

/** Null if it worked, otherwise why not. */
suspend fun deleteRecordings(delete: suspend () -> Unit): LinkException.Reason? = try {
    delete()
    null
} catch (e: LinkException) {
    Logs.warn("recordings could not be deleted", e)
    e.reason
}

fun textFor(reason: LinkException.Reason): Int = when (reason) {
    LinkException.Reason.OFFLINE -> R.string.alert_media_offline
    LinkException.Reason.REFUSED -> R.string.alert_media_refused
    LinkException.Reason.NOT_PAIRED -> R.string.link_not_paired
    LinkException.Reason.DAMAGED -> R.string.alert_media_damaged
    LinkException.Reason.LOCKED -> R.string.alert_media_locked
}
