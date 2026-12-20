package io.github.pbassill.homeward.alert

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.parent.ParentParts
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.HomewardTheme
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.launch

/** The SOS screen. It shows over the lock screen, turns the display on, and keeps it on. Not exported. */
class AlertActivity : ComponentActivity() {
    private val centre get() = ParentParts.of(this, graph).alerts

    /** The alert the parent asked to see. Null shows whichever needs somebody. */
    private var wanted by mutableStateOf<String?>(null)
    private var cannotDial by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        // Only a fresh start follows the intent: turning the phone round must not open the dialler again.
        if (savedInstanceState == null) follow(intent) else wanted = savedInstanceState.getString(KEY)
        setContent {
            HomewardTheme {
                CompositionLocalProvider(LocalGraph provides graph) {
                    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
                        Column(Modifier.padding(padding)) { Content() }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        follow(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY, wanted)
    }

    private fun follow(intent: Intent) {
        wanted = intent.getStringExtra(KEY)
        if (!intent.getBooleanExtra(DIAL, false)) return
        centre.alerts.value.firstOrNull { it.key == wanted && !it.drill }?.let { alert ->
            graph.scope.launch { centre.acknowledge(alert) }
            whenUnlocked(this, evenIfUnsure = true) { cannotDial = !Dialler.open(this) }
        }
    }

    @Composable
    private fun Content() {
        val alerts by centre.alerts.collectAsStateWithLifecycle()
        val seen by centre.seen.collectAsStateWithLifecycle()
        val active = alerts.filter { it.isActive }
        // One that nobody has answered here comes before whatever was being looked at.
        val unanswered = active.firstOrNull { it.key !in seen && !centre.isAcknowledged(it) }
        val shown = unanswered ?: alerts.firstOrNull { it.key == wanted } ?: active.firstOrNull()
        // Once it is over, a phone lying on a table no longer shows where the child is.
        LaunchedEffect(active.isEmpty()) { setShowWhenLocked(active.isNotEmpty()) }
        if (shown == null) {
            Page(stringResource(R.string.alert_detail_title)) {
                Body(stringResource(R.string.alert_none_active))
                SecondaryButton(stringResource(R.string.alert_close), ::finish)
            }
        } else {
            LaunchedEffect(shown.key) { wanted = shown.key }
            AlertScreen(shown, active.filter { it.key != shown.key }, cannotDial, onSwitch = { wanted = it.key }, onClose = ::finish)
        }
    }

    companion object {
        private const val KEY = "alert"
        private const val DIAL = "dial"

        /** @param dial also stops the siren and opens the dialler, for the button on the notification. */
        fun intent(context: Context, key: String? = null, dial: Boolean = false): Intent =
            Intent(context, AlertActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(KEY, key)
                .putExtra(DIAL, dial)
    }
}

/**
 * Runs [action] once the phone is unlocked, asking for the PIN if it is not. The SOS screen shows on a locked
 * phone, which might be in anybody's hands.
 */
fun whenUnlocked(activity: Activity?, evenIfUnsure: Boolean = false, action: () -> Unit) {
    val keyguard = activity?.getSystemService(KeyguardManager::class.java)
    if (activity == null || keyguard == null || !keyguard.isKeyguardLocked) return action()
    keyguard.requestDismissKeyguard(
        activity,
        object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = action()

            override fun onDismissError() {
                if (evenIfUnsure) action()
            }
        },
    )
}
