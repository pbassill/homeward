package io.github.pbassill.homeward.guard.ui

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.guard.ManualSetting
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.launch

private fun titleOf(setting: ManualSetting): Pair<Int, Int> = when (setting) {
    ManualSetting.SCREEN_LOCK -> R.string.guard_manual_lock to R.string.guard_manual_lock_text
    ManualSetting.LOCK_SOUND_OFF -> R.string.guard_manual_lock_sound to R.string.guard_manual_lock_sound_text
    ManualSetting.NETWORK_LOCATION -> R.string.guard_manual_location to R.string.guard_manual_location_text
    ManualSetting.NO_DURESS_PIN -> R.string.guard_manual_duress to R.string.guard_manual_duress_text
    ManualSetting.AUTO_REBOOT -> R.string.guard_manual_reboot to R.string.guard_manual_reboot_text
    ManualSetting.WIFI_STAYS_ON -> R.string.guard_manual_wifi to R.string.guard_manual_wifi_text
    ManualSetting.USB_PORT -> R.string.guard_manual_usb to R.string.guard_manual_usb_text
    ManualSetting.HOMEWARD_NETWORK -> R.string.guard_manual_network to R.string.guard_manual_network_text
    ManualSetting.UPDATES -> R.string.guard_manual_updates to R.string.guard_manual_updates_text
}

@Composable
fun ManualSettingsScreen() = WithSetup(R.string.guard_manual_title) { setup ->
    val context = LocalContext.current
    val state by setup.setup.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var hasLock by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        hasLock = context.getSystemService(KeyguardManager::class.java).isDeviceSecure
        onPauseOrDispose {}
    }
    Page(stringResource(R.string.guard_manual_title)) {
        Body(stringResource(R.string.guard_manual_text))
        if (!hasLock) Notice(stringResource(R.string.guard_manual_lock_missing), NoticeKind.PROBLEM)
        ManualSetting.entries.forEach { setting ->
            val (title, text) = titleOf(setting)
            TickRow(stringResource(title), setting in state.manualDone, stringResource(text)) { done ->
                scope.launch { setup.setManual(setting, done) }
            }
        }
        SecondaryButton(stringResource(R.string.open_settings), { openSettings(context) })
    }
}

/** A tick box whose whole row can be pressed. */
@Composable
internal fun TickRow(title: String, ticked: Boolean, text: String? = null, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(ticked, role = Role.Checkbox, onValueChange = onChange).padding(vertical = 8.dp)) {
        Checkbox(ticked, onCheckedChange = null, Modifier.padding(end = 16.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (text != null) Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun openSettings(context: Context) {
    try {
        context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Logs.warn("could not open Settings", e)
    }
}
