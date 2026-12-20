package io.github.pbassill.homeward.alert.recording

import android.content.ActivityNotFoundException
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.deleteRecordings
import io.github.pbassill.homeward.alert.textFor
import io.github.pbassill.homeward.alert.whenUnlocked
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.ConfirmDialog
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private val fileDate = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm").withZone(ZoneOffset.UTC)

/** Saving a copy outside the app, and deleting from the relay. Both need an unlocked phone. */
@Composable
fun EvidenceButtons(sosId: String, device: String, alert: Alert?) {
    Save(sosId, device, alert)
    // While it is still recording, deleting could only lose evidence.
    if (alert?.isActive != true) Delete(sosId)
}

@Composable
private fun Save(sosId: String, device: String, alert: Alert?) {
    val clock = LocalGraph.current.clock
    val activity = LocalActivity.current
    val jobs = parentParts().evidence
    val states by jobs.state.collectAsStateWithLifecycle()
    var noPicker by remember { mutableStateOf(false) }
    val choosePlace = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) jobs.save(sosId, device, alert, uri)
    }
    fun choose() {
        val at = alert?.startedAt ?: alert?.receivedAt ?: clock.now()
        noPicker = try {
            choosePlace.launch("homeward-sos-${fileDate.format(Instant.ofEpochMilli(at))}.zip")
            false
        } catch (e: ActivityNotFoundException) {
            Logs.warn("there is no file picker", e)
            true
        }
    }

    Body(stringResource(R.string.alert_save_text))
    SecondaryButton(stringResource(R.string.alert_save), { whenUnlocked(activity) { choose() } })
    if (noPicker) Notice(stringResource(R.string.parent_no_app), NoticeKind.PROBLEM)
    states[sosId]?.let { ExportStatus(it) }
}

@Composable
private fun Delete(sosId: String) {
    val media = LocalGraph.current.mediaDownload
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Int?>(null) }
    SecondaryButton(stringResource(R.string.alert_delete), { whenUnlocked(activity) { asking = true } }, danger = true)
    result?.let { Notice(stringResource(it), if (it == R.string.alert_deleted) NoticeKind.INFORMATION else NoticeKind.PROBLEM) }
    if (asking) {
        ConfirmDialog(
            stringResource(R.string.alert_delete_title), stringResource(R.string.alert_delete_text), stringResource(R.string.alert_delete),
            onConfirm = {
                asking = false
                scope.launch { result = deleteRecordings { media.deleteAll(sosId) }?.let(::textFor) ?: R.string.alert_deleted }
            },
            onDismiss = { asking = false },
        )
    }
}

@Composable
private fun ExportStatus(state: ExportState) = when (state) {
    is ExportState.Working -> Notice(stringResource(R.string.alert_saving, state.done, state.total))
    is ExportState.Finished ->
        if (state.report.missing == 0) {
            Notice(pluralStringResource(R.plurals.alert_saved, state.report.saved, state.report.saved))
        } else {
            Notice(stringResource(R.string.alert_saved_incomplete, state.report.saved, state.report.missing), NoticeKind.PROBLEM)
        }
    ExportState.Offline -> Notice(stringResource(R.string.alert_save_offline), NoticeKind.PROBLEM)
    ExportState.Refused -> Notice(stringResource(R.string.alert_media_refused), NoticeKind.PROBLEM)
    ExportState.CannotWrite -> Notice(stringResource(R.string.alert_save_cannot_write), NoticeKind.PROBLEM)
}
