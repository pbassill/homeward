package io.github.pbassill.homeward.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.appGraph
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.guard.ui.ReleaseScreen
import io.github.pbassill.homeward.link.LinkService
import io.github.pbassill.homeward.pairing.SetUpFlow

class MainActivity : ComponentActivity() {
    private var request by mutableStateOf<OpenRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) request = requestIn(intent)
        val graph = appGraph
        setContent {
            HomewardTheme {
                CompositionLocalProvider(LocalGraph provides graph) {
                    val family by graph.family.info.collectAsStateWithLifecycle()
                    Surface(color = MaterialTheme.colorScheme.background) {
                        when (val info = family) {
                            null -> SetUp(graph)
                            else -> {
                                AskForNotifications()
                                Shell(graph.screens, info.self.role, request, onRequestDone = { request = null })
                            }
                        }
                    }
                }
            }
        }
    }

    /** Opening the app is the surest moment to start the service, if Android refused it earlier. */
    override fun onStart() {
        super.onStart()
        if (appGraph.family.info.value != null) LinkService.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        request = requestIn(intent)
    }

    private fun requestIn(intent: Intent): OpenRequest? =
        intent.getStringExtra(ROUTE)?.let { OpenRequest(it, intent.getStringExtra(ARGUMENT)) }

    companion object {
        private const val ROUTE = "route"
        private const val ARGUMENT = "argument"

        /** For notifications: opens the app at a registered screen. */
        fun intent(context: Context, route: String, argument: String? = null): Intent =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(ROUTE, route)
                .putExtra(ARGUMENT, argument)
    }
}

@Composable
private fun SetUp(graph: Graph) {
    val guard = (graph.guard as? GuardSetup)?.setup?.collectAsStateWithLifecycle()?.value
    SetUpFlow(canRelease = guard?.canRelease == true, release = { ReleaseScreen() })
}

/** Without this a parent would not see an alert. Android shows its own question, at most twice ever. */
@Composable
private fun AskForNotifications() {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
