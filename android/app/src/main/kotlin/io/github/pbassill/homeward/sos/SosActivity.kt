package io.github.pbassill.homeward.sos

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.ui.HomewardTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The only place where an SOS begins. Opening it does nothing by itself, whatever the intent says: the child
 * must hold the button. Because this is on the screen then, Android allows the camera and the microphone.
 */
class SosActivity : ComponentActivity() {
    private var drill by mutableStateOf(false)
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        drill = intent.isDrill()
        setContent {
            HomewardTheme {
                val family by graph.family.info.collectAsStateWithLifecycle()
                val sos by graph.sosState.active.collectAsStateWithLifecycle()
                SosScreen(
                    ready = family?.self?.role == Role.CHILD,
                    drill = drill,
                    practising = sos?.drill == true,
                    onStopPractice = { Sos.of(this).engine.stopPractice() },
                    onHeld = ::start,
                    onReal = { drill = false },
                    onClose = ::finishAndRemoveTask,
                )
            }
        }
    }

    /** The widget, the tile and the notification always mean a real one, even if practice was on the screen. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        drill = intent.isDrill()
    }

    /** Practice must not still be here when the child needs real help later. */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) finishAndRemoveTask()
    }

    private fun start() {
        if (asked) return
        asked = true
        // The display is about to go dark, and this must not light it again.
        setTurnScreenOn(false)
        val engine = Sos.of(this).engine
        val drill = drill
        // An earlier SOS may still be going on, so only this count shows that this hold has been heard.
        val before = engine.holdsHeard.value
        try {
            SosService.start(this, drill)
        } catch (e: RuntimeException) {
            Logs.warn("Android refused the SOS service; going on without it", e)
            engine.begin(drill)
        }
        // Not tied to this activity, which may be gone before the service answers.
        val heard = graph.scope.launch {
            if (withTimeoutOrNull(SERVICE_MILLIS) { engine.holdsHeard.first { it > before } } != null) return@launch
            Logs.warn("the SOS service did not answer; going on without it")
            engine.begin(drill)
        }
        lifecycleScope.launch {
            // Stay on the screen until the service has been told: only then does Android allow the camera.
            heard.join()
            finishAndRemoveTask()
        }
    }

    private fun Intent.isDrill() = getBooleanExtra(DRILL, false)

    companion object {
        private const val DRILL = "drill"
        private const val SERVICE_MILLIS = 3_000L

        /** [drill] is for practising: the parents see that it is not real. */
        fun intent(context: Context, drill: Boolean = false): Intent =
            Intent(context, SosActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(DRILL, drill)
    }
}
