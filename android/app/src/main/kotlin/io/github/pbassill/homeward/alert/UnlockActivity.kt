package io.github.pbassill.homeward.alert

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.HomewardTheme
import io.github.pbassill.homeward.ui.MainActivity
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton

/**
 * Asks for the PIN after a restart, because what has arrived may be an SOS. It works before the first unlock, when
 * [AlertActivity] cannot, and shows nothing that is private. Not exported.
 */
class UnlockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        val alerts = graph.alerts
        setContent {
            val waiting by alerts.maybeWaiting.collectAsStateWithLifecycle()
            LaunchedEffect(waiting) { if (!waiting) goOn(alerts.alerts.value.any { it.isActive }) }
            HomewardTheme {
                Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
                    Column(Modifier.padding(padding)) {
                        Page(stringResource(R.string.alert_sealed_title)) {
                            Body(stringResource(R.string.alert_sealed_text))
                            PrimaryButton(stringResource(R.string.alert_sealed_unlock), { whenUnlocked(this@UnlockActivity) {} })
                        }
                    }
                }
            }
        }
    }

    /** By now it has been read. */
    private fun goOn(isSos: Boolean) {
        startActivity(if (isSos) AlertActivity.intent(this) else Intent(this, MainActivity::class.java))
        finish()
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, UnlockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
