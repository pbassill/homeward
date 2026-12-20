package io.github.pbassill.homeward.sos

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.github.pbassill.homeward.contract.SosState

/**
 * The only way to start `SosService` without the child holding the button: an SOS was already active when
 * the process died. `SosEntryPointsTest` fails if anything else learns to do it.
 */
internal object SosResume {
    fun start(context: Context, state: SosState) {
        if (state.active.value == null) return
        ContextCompat.startForegroundService(context, Intent(context, SosService::class.java))
    }
}
