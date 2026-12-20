package io.github.pbassill.homeward.guard.ui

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
import io.github.pbassill.homeward.contract.PairingException
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.ConfirmDialog
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SecureScreen
import kotlinx.coroutines.launch

/** Takes every control off the phone with the recovery code, and then lets it leave the family. */
@Composable
fun ReleaseScreen() = WithSetup(R.string.guard_release_title) { setup ->
    val state by setup.setup.collectAsStateWithLifecycle()
    var result by remember { mutableStateOf<ReleaseResult?>(null) }
    Page(stringResource(R.string.guard_release_title)) {
        if (state.released) Released(leftOver = result is ReleaseResult.Incomplete) else Release(result) { result = it }
    }
}

@Composable
private fun Release(result: ReleaseResult?, onResult: (ReleaseResult) -> Unit) {
    val guard = LocalGraph.current.guard
    val scope = rememberCoroutineScope()
    val typed = remember { TextFieldState() }
    var busy by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    SecureScreen()
    Body(stringResource(R.string.guard_release_text))
    CodeField(typed)
    when (result) {
        is ReleaseResult.WrongCode -> Notice(wrongCodeText(result.retryAfterMillis), NoticeKind.PROBLEM)
        is ReleaseResult.Incomplete -> Notice(stringResource(R.string.guard_release_incomplete), NoticeKind.PROBLEM)
        ReleaseResult.Released, null -> Unit
    }
    PrimaryButton(stringResource(R.string.guard_release_button), { asking = true }, enabled = typed.text.isNotBlank(), busy = busy)
    if (asking) {
        ConfirmDialog(
            stringResource(R.string.guard_release_title),
            stringResource(R.string.guard_release_confirm),
            stringResource(R.string.guard_release_button),
            onConfirm = {
                asking = false
                busy = true
                scope.launch {
                    try {
                        onResult(guard.release(typed.text.toString()))
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { asking = false },
        )
    }
}

@Composable
private fun Released(leftOver: Boolean) {
    val pairing = LocalGraph.current.pairing
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (leftOver) {
        Notice(stringResource(R.string.guard_release_left_over), NoticeKind.PROBLEM)
    } else {
        Notice(stringResource(R.string.guard_released_text))
    }
    val family by LocalGraph.current.family.info.collectAsStateWithLifecycle()
    if (family == null) return Body(stringResource(R.string.guard_release_uninstall))
    Notice(stringResource(R.string.guard_released_still_in_family), NoticeKind.PROBLEM)
    Body(stringResource(R.string.guard_release_next))
    if (failed) Notice(stringResource(R.string.guard_release_leave_failed), NoticeKind.PROBLEM)
    PrimaryButton(stringResource(R.string.guard_release_leave), { asking = true })
    if (asking) {
        ConfirmDialog(
            stringResource(R.string.guard_release_leave),
            stringResource(R.string.guard_release_leave_text),
            stringResource(R.string.guard_release_leave),
            onConfirm = {
                asking = false
                scope.launch {
                    try {
                        pairing.leave()
                    } catch (_: PairingException) {
                        failed = true
                    }
                }
            },
            onDismiss = { asking = false },
        )
    }
}
