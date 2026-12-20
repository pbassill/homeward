package io.github.pbassill.homeward.alert

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.Stopping
import io.github.pbassill.homeward.parent.CheckRow
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.launch

/**
 * Ends the SOS for everyone, which also stops the child's phone recording. It takes three deliberate steps on an
 * unlocked phone: the button, a tick to say how the parent knows, and the button again.
 */
@Composable
internal fun EndSos(alert: Alert, child: String) {
    val graph = LocalGraph.current
    val centre = parentParts().alerts
    val activity = LocalActivity.current
    var asking by remember(alert.key) { mutableStateOf(false) }
    var failed by remember(alert.key) { mutableStateOf(false) }
    val title = stringResource(if (alert.drill) R.string.alert_end_drill else R.string.alert_end)
    SecondaryButton(title, { whenUnlocked(activity) { asking = true } }, danger = true)
    if (failed) Notice(stringResource(R.string.alert_end_failed), NoticeKind.PROBLEM)
    if (asking) {
        Confirm(
            alert, child, title,
            onEnd = {
                asking = false
                graph.scope.launch { failed = !centre.end(alert) }
            },
            onKeep = { asking = false },
        )
    }
}

@Composable
private fun Confirm(alert: Alert, child: String, title: String, onEnd: () -> Unit, onKeep: () -> Unit) {
    var certain by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onKeep,
        title = { Text(title) },
        text = {
            // With large text this does not fit on the screen, and the rest must still be within reach.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Body(stringResource(R.string.alert_end_text, child))
                val label = if (alert.drill) R.string.alert_end_certain_drill else R.string.alert_end_certain
                CheckRow(stringResource(label, child), certain) { certain = it }
            }
        },
        confirmButton = { TextButton(onEnd, enabled = certain) { Text(stringResource(R.string.alert_end_now)) } },
        dismissButton = { TextButton(onKeep) { Text(stringResource(R.string.alert_end_keep)) } },
    )
}

/** Once it is ended: whether the child's phone has really stopped. Only that phone can say so. */
@Composable
internal fun Stopped(alert: Alert, child: String, now: Long) {
    val graph = LocalGraph.current
    val centre = parentParts().alerts
    var sent by remember(alert.key) { mutableStateOf(false) }
    when (alert.stopping) {
        Stopping.NOT_ASKED -> return
        Stopping.CONFIRMED -> {
            val at = Times.at(checkNotNull(alert.stoppedAt), now)
            return Notice(stringResource(R.string.alert_stop_confirmed, child, at))
        }
        Stopping.WAITING -> Notice(stringResource(R.string.alert_stop_waiting, child), NoticeKind.PROBLEM)
        Stopping.STILL_RECORDING -> {
            val at = Times.at(checkNotNull(alert.recordingAt), now)
            Notice(stringResource(R.string.alert_stop_still, child, at), NoticeKind.PROBLEM)
        }
    }
    SecondaryButton(stringResource(R.string.alert_stop_again), { graph.scope.launch { sent = centre.endAgain(alert) } })
    if (sent) Body(stringResource(R.string.alert_stop_again_sent))
}
