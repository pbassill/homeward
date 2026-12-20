package io.github.pbassill.homeward.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SecureScreen

private enum class Step { CHOOSE, CREATE, JOIN, RELEASE }

/**
 * What an unpaired phone shows. It ends by itself when the phone is in a family.
 *
 * @param canRelease Homeward controls this phone although it is in no family.
 * @param release the screen that gives up that control.
 */
@Composable
fun SetUpFlow(canRelease: Boolean, release: @Composable () -> Unit) {
    var step by rememberSaveable { mutableStateOf(Step.CHOOSE) }
    BackHandler(step != Step.CHOOSE) { step = Step.CHOOSE }
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        when (step) {
            Step.CHOOSE -> Page(stringResource(R.string.setup_title)) {
                Body(stringResource(R.string.setup_text))
                PrimaryButton(stringResource(R.string.setup_join), { step = Step.JOIN })
                SecondaryButton(stringResource(R.string.setup_create), { step = Step.CREATE })
                if (canRelease) {
                    Notice(stringResource(R.string.setup_still_managed))
                    SecondaryButton(stringResource(R.string.guard_release_link), { step = Step.RELEASE }, danger = true)
                }
            }
            Step.RELEASE -> release()
            Step.CREATE -> CreateFamily()
            Step.JOIN -> JoinFamily()
        }
    }
}

@Composable
private fun CreateFamily() {
    val pairing = LocalGraph.current.pairing
    val action = rememberAction()
    var address by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    // Not saved: it is a secret, and saved state is written to disk.
    val token = remember { TextFieldState() }
    SecureScreen()
    Page(stringResource(R.string.create_title)) {
        Body(stringResource(R.string.create_text))
        Field(stringResource(R.string.create_address), address, { address = it }, KeyboardType.Uri)
        OutlinedSecureTextField(token, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.create_token)) })
        Field(stringResource(R.string.create_name), name, { name = it }, KeyboardType.Text)
        action.error?.let { Notice(stringResource(textFor(it)), NoticeKind.PROBLEM) }
        PrimaryButton(
            stringResource(R.string.create_button),
            onClick = { action.run { pairing.createFamily(address, token.text.toString().trim(), name) } },
            enabled = address.isNotBlank() && token.text.isNotBlank() && name.isNotBlank(),
            busy = action.busy,
        )
    }
}

@Composable
private fun JoinFamily() {
    val pairing = LocalGraph.current.pairing
    val action = rememberAction()
    var scanning by rememberSaveable { mutableStateOf(true) }
    Page(stringResource(R.string.join_title)) {
        val error = action.error
        when {
            action.busy -> Notice(stringResource(R.string.join_working))
            error != null -> {
                Notice(stringResource(textFor(error)), NoticeKind.PROBLEM)
                PrimaryButton(stringResource(R.string.join_again), {
                    action.forget()
                    scanning = true
                })
            }
            scanning -> {
                Body(stringResource(R.string.join_text))
                QrScanner { text ->
                    scanning = false
                    action.run { pairing.join(text) }
                }
            }
            // The app was recreated halfway through, so start again.
            else -> PrimaryButton(stringResource(R.string.join_again), { scanning = true })
        }
    }
}

@Composable
internal fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    type: KeyboardType,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = if (type == KeyboardType.Text) KeyboardCapitalization.Words else KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = type,
        ),
    )
}
