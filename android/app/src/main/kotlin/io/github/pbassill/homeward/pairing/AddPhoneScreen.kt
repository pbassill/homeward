package io.github.pbassill.homeward.pairing

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecureScreen
import androidx.compose.ui.semantics.Role as SemanticsRole

@Composable
fun AddPhoneScreen(navigator: Navigator) {
    var role by rememberSaveable { mutableStateOf(Role.CHILD) }
    var name by rememberSaveable { mutableStateOf("") }
    var attempt by remember { mutableStateOf<Int?>(null) }
    val owner = rememberOwnerGate()
    val title = stringResource(R.string.add_phone_title)
    Page(stringResource(R.string.add_phone_title)) {
        val current = attempt
        if (current == null) {
            RoleChoice(role) { role = it }
            if (role == Role.CHILD) Body(stringResource(R.string.add_phone_child_first))
            Field(stringResource(R.string.add_phone_name), name, { name = it }, KeyboardType.Text)
            PrimaryButton(stringResource(R.string.add_phone_show), { owner.ask(title) { attempt = 0 } }, enabled = name.isNotBlank())
        } else {
            OneAttempt(current, role, name, onAgain = { owner.ask(title) { attempt = current + 1 } }, onDone = navigator::back)
        }
        owner.Outcome()
    }
}

@Composable
private fun RoleChoice(chosen: Role, onChoose: (Role) -> Unit) {
    Column(Modifier.selectableGroup()) {
        listOf(Role.CHILD to R.string.add_phone_child, Role.PARENT to R.string.add_phone_parent).forEach { (role, label) ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .selectable(role == chosen, role = SemanticsRole.RadioButton) { onChoose(role) },
                Arrangement.spacedBy(12.dp),
                Alignment.CenterVertically,
            ) {
                RadioButton(selected = role == chosen, onClick = null)
                Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun OneAttempt(attempt: Int, role: Role, name: String, onAgain: () -> Unit, onDone: () -> Unit) {
    val pairing = LocalGraph.current.pairing
    var state by remember(attempt) { mutableStateOf<AddPhoneState?>(null) }
    LaunchedEffect(attempt) { pairing.addPhone(role, name).collect { state = it } }
    when (val now = state) {
        null -> Notice(stringResource(R.string.add_phone_preparing))
        is AddPhoneState.ShowCode -> {
            SecureScreen()
            KeepScreenOn()
            Body(stringResource(R.string.add_phone_scan))
            QrCode(now.qrText, stringResource(R.string.add_phone_code_description))
            Notice(stringResource(R.string.add_phone_secret))
        }
        is AddPhoneState.Added -> {
            Notice(stringResource(R.string.add_phone_done, name.trim()))
            PrimaryButton(stringResource(R.string.done), onDone)
        }
        is AddPhoneState.Failed -> {
            Notice(stringResource(textFor(now.error)), NoticeKind.PROBLEM)
            PrimaryButton(stringResource(R.string.add_phone_again), onAgain)
        }
    }
}

@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}
