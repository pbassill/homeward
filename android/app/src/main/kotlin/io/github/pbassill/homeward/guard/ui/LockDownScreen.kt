package io.github.pbassill.homeward.guard.ui

import android.text.format.DateUtils
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.guard.CodeResult
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecureScreen
import kotlinx.coroutines.launch

/** Turns USB debugging off for good, or, with the recovery code, allows it again. */
@Composable
fun LockDownScreen(navigator: Navigator) = WithSetup(R.string.guard_lockdown_title) { setup ->
    val state by setup.setup.collectAsStateWithLifecycle()
    Page(stringResource(R.string.guard_lockdown_title)) {
        when {
            state.lockedDown -> Undo(setup)
            !state.recoverySaved -> {
                Body(stringResource(R.string.guard_lockdown_text))
                Notice(stringResource(R.string.guard_lockdown_needs_code), NoticeKind.PROBLEM)
                PrimaryButton(stringResource(R.string.guard_recovery_title), { navigator.open(GuardRoutes.RECOVERY) })
            }
            else -> LockDown(setup)
        }
    }
}

@Composable
private fun LockDown(setup: GuardSetup) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    Body(stringResource(R.string.guard_lockdown_text))
    if (failed) Notice(stringResource(R.string.guard_lockdown_failed), NoticeKind.PROBLEM)
    PrimaryButton(
        stringResource(R.string.guard_lockdown_button),
        onClick = {
            busy = true
            scope.launch {
                try {
                    failed = !setup.lockDown()
                } finally {
                    busy = false
                }
            }
        },
        busy = busy,
    )
}

@Composable
private fun Undo(setup: GuardSetup) {
    val scope = rememberCoroutineScope()
    val typed = remember { TextFieldState() }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CodeResult?>(null) }
    SecureScreen()
    Notice(stringResource(R.string.guard_lockdown_done))
    Body(stringResource(R.string.guard_lockdown_undo_text))
    CodeField(typed)
    when (val last = result) {
        is CodeResult.Wrong -> Notice(wrongCodeText(last.retryAfterMillis), NoticeKind.PROBLEM)
        CodeResult.Failed -> Notice(stringResource(R.string.guard_lockdown_undo_failed), NoticeKind.PROBLEM)
        CodeResult.Right, null -> Unit
    }
    PrimaryButton(
        stringResource(R.string.guard_lockdown_undo),
        onClick = {
            busy = true
            scope.launch {
                try {
                    result = setup.undoLockDown(typed.text.toString())
                    if (result !is CodeResult.Wrong) typed.clearText()
                } finally {
                    busy = false
                }
            }
        },
        enabled = typed.text.isNotBlank(),
        busy = busy,
    )
}

@Composable
internal fun wrongCodeText(retryAfterMillis: Long): String =
    stringResource(R.string.guard_release_wrong, DateUtils.formatElapsedTime((retryAfterMillis + 999) / 1000))
