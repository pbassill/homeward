package io.github.pbassill.homeward.guard.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SecureScreen
import kotlinx.coroutines.launch

private enum class RecoveryStep { START, SHOW, TYPE }

@Composable
fun RecoveryScreen(navigator: Navigator) = WithSetup(R.string.guard_recovery_title) { setup ->
    SecureScreen()
    val state by setup.setup.collectAsStateWithLifecycle()
    Page(stringResource(R.string.guard_recovery_title)) {
        if (state.recoverySaved) {
            Notice(stringResource(R.string.guard_recovery_done))
            PrimaryButton(stringResource(R.string.done), navigator::back)
        } else {
            NewCode(setup)
        }
    }
}

/** Nothing here is kept in saved state, which is written to disk. Leaving the screen means starting again. */
@Composable
private fun NewCode(setup: GuardSetup) {
    val scope = rememberCoroutineScope()
    val typed = remember { TextFieldState() }
    var step by remember { mutableStateOf(RecoveryStep.START) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }

    fun run(work: suspend () -> Unit) {
        busy = true
        problem = null
        scope.launch {
            try {
                work()
            } finally {
                busy = false
            }
        }
    }

    fun make() = run {
        val made = setup.newRecoveryCode()
        typed.clearText()
        code = made.orEmpty()
        step = if (made == null) RecoveryStep.START else RecoveryStep.SHOW
        if (made == null) problem = R.string.guard_recovery_not_saved
    }

    Body(stringResource(R.string.guard_recovery_text))
    problem?.let { Notice(stringResource(it), NoticeKind.PROBLEM) }
    when (step) {
        RecoveryStep.START -> PrimaryButton(stringResource(R.string.guard_recovery_make), ::make, busy = busy)
        RecoveryStep.SHOW -> {
            Body(stringResource(R.string.guard_recovery_write))
            Text(code, style = MaterialTheme.typography.headlineMedium, fontFamily = FontFamily.Monospace)
            PrimaryButton(stringResource(R.string.guard_recovery_written), {
                code = ""
                step = RecoveryStep.TYPE
            })
        }
        RecoveryStep.TYPE -> {
            Body(stringResource(R.string.guard_recovery_type))
            CodeField(typed)
            PrimaryButton(
                stringResource(R.string.guard_recovery_confirm),
                { run { if (!setup.confirmRecoveryCode(typed.text.toString())) problem = R.string.guard_recovery_mismatch } },
                enabled = typed.text.isNotBlank(),
                busy = busy,
            )
            if (!busy) SecondaryButton(stringResource(R.string.guard_recovery_again), ::make)
        }
    }
}
