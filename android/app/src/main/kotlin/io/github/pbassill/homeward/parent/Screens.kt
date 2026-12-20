package io.github.pbassill.homeward.parent

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.ui.LocalGraph

/** Routes of this team's screens. */
object Routes {
    const val HOME = "parent-home"
    const val MAP = "parent-map"
    const val MESSAGES = "parent-messages"
    const val INTERNET = "parent-internet"
    const val TIMES = "parent-times"
    const val SITES = "parent-sites"
    const val NUMBERS = "parent-numbers"
    const val SETTINGS = "parent-settings"
    const val HEALTH = "parent-health"
    const val ALERT = "alert-detail"
    const val HISTORY = "alert-history"
    const val RECORDING = "alert-recording"

    /** Owned by the foundation: the list of phones, where they are added and removed. */
    const val FAMILY = "family"
}

@Composable
fun peerName(peer: Peer?): String = peer?.name ?: stringResource(R.string.name_unknown)

@Composable
fun childrenOfFamily(): List<Peer> {
    val info by LocalGraph.current.family.info.collectAsStateWithLifecycle()
    return info?.children.orEmpty()
}

/** One of several, as chips. Each [options] entry is a value and its label. [colourOf] puts a dot of that colour before it. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, chosen: T, colourOf: ((T) -> Color)? = null, onChoose: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            val dot: (@Composable () -> Unit)? = colourOf?.let { { Box(Modifier.size(12.dp).background(it(value), CircleShape)) } }
            FilterChip(selected = value == chosen, onClick = { onChoose(value) }, label = { Text(label) }, leadingIcon = dot)
        }
    }
}

@Composable
fun SwitchRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(on, role = Role.Switch, onValueChange = onChange),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
fun CheckRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(on, role = Role.Checkbox, onValueChange = onChange),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Checkbox(checked = on, onCheckedChange = null)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
    }
}

/** Opens something outside the app. False if the phone has nothing that can. */
fun Context.tryToOpen(intent: Intent): Boolean = try {
    startActivity(if (this is Activity) intent else intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (e: ActivityNotFoundException) {
    Logs.warn("nothing on this phone can open that", e)
    false
} catch (e: SecurityException) {
    Logs.warn("not allowed to open that", e)
    false
}
