package io.github.pbassill.homeward.parent.internet

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.parent.Choice
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

object Until {
    /** The next time the clock says [time], which is today or tomorrow. */
    fun next(time: LocalTime, now: Long, zone: ZoneId): Long {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val first = today.atTime(time).atZone(zone).toInstant().toEpochMilli()
        return if (first > now) first else today.plusDays(1).atTime(time).atZone(zone).toInstant().toEpochMilli()
    }
}

private const val MINUTE = 60_000L
private val lengths = listOf(30, 60, 120)

/** Asks until when: a length of time, or a time on the clock. The answer is always shown in full before it is used. */
@Composable
fun UntilDialog(title: String, zone: ZoneId, onChoose: (Long) -> Unit, onDismiss: () -> Unit) {
    val clock = LocalGraph.current.clock
    var until by remember { mutableStateOf<Long?>(null) }
    var picked by remember { mutableStateOf<Int?>(null) }
    var choosingTime by remember { mutableStateOf(false) }
    if (choosingTime) {
        TimeDialog(
            LocalTime.of(7, 0),
            onChoose = {
                until = Until.next(it, clock.now(), zone)
                picked = null
                choosingTime = false
            },
            onDismiss = { choosingTime = false },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            // With large text this does not fit on the screen, and the rest must still be within reach.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val options = lengths.map { it to pluralStringResource(R.plurals.parent_for_minutes, it, it) }
                Choice(options + (0 to stringResource(R.string.parent_until_time)), picked ?: -1) { minutes ->
                    if (minutes == 0) {
                        choosingTime = true
                    } else {
                        picked = minutes
                        until = clock.now() + minutes * MINUTE
                    }
                }
                until?.let { Body(stringResource(R.string.parent_until_value, Times.at(it, clock.now(), zone))) }
            }
        },
        confirmButton = {
            TextButton({ until?.let(onChoose) }, enabled = until != null) { Text(stringResource(R.string.parent_until_confirm)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimeDialog(start: LocalTime, onChoose: (LocalTime) -> Unit, onDismiss: () -> Unit) {
    val state = rememberTimePickerState(start.hour, start.minute, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.parent_time_title)) },
        text = { TimeInput(state) },
        confirmButton = {
            TextButton({ onChoose(LocalTime.of(state.hour, state.minute)) }) { Text(stringResource(R.string.parent_time_set)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
