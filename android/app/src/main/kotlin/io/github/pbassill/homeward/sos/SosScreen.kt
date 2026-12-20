package io.github.pbassill.homeward.sos

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton

/** Practice records sound and video like the real thing, so it says so for as long as it runs, and anyone can stop it. */
@Composable
fun PracticeRunning(onStop: () -> Unit) {
    Notice(stringResource(R.string.sos_drill_running))
    SecondaryButton(stringResource(R.string.sos_drill_stop), onStop)
}

/**
 * It looks the same whether or not a real SOS is already going on.
 *
 * @param practising practice is being recorded now.
 */
@Composable
fun SosScreen(
    ready: Boolean,
    drill: Boolean,
    practising: Boolean,
    onStopPractice: () -> Unit,
    onHeld: () -> Unit,
    onReal: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(if (drill) R.string.sos_drill_title else R.string.sos_title),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
            if (ready) {
                HoldButton(
                    stringResource(R.string.sos_button),
                    stringResource(if (drill) R.string.sos_drill_button_description else R.string.sos_button_description),
                    stringResource(if (drill) R.string.sos_drill_button_action else R.string.sos_button_action),
                    onHeld,
                )
                // Below the button, which must not move.
                if (practising) PracticeRunning(onStopPractice)
                Text(
                    stringResource(if (drill) R.string.sos_drill_text else R.string.sos_text),
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                )
                if (drill) SecondaryButton(stringResource(R.string.sos_drill_real), onReal, danger = true)
            } else {
                Notice(stringResource(R.string.sos_not_ready), NoticeKind.PROBLEM)
            }
            SecondaryButton(stringResource(R.string.sos_close), onClose)
        }
    }
}
