package io.github.pbassill.homeward.guard.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.guard.policy.BrowserPolicy
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.launch

/**
 * Has a parent see for themselves that the browser obeys, because nothing else can prove it. An app may not
 * open `chrome://policy` in the browser, so the parent types it.
 */
@Composable
fun BrowserCheckScreen(navigator: Navigator) = WithSetup(R.string.guard_browser_title) { setup -> BrowserCheck(setup, navigator) }

@Composable
private fun BrowserCheck(setup: GuardSetup, navigator: Navigator) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by setup.setup.collectAsStateWithLifecycle()
    var version by remember { mutableStateOf(browserVersion(context)) }
    var sawRules by rememberSaveable { mutableStateOf(false) }
    var sawBlock by rememberSaveable { mutableStateOf(false) }
    var sawAllowed by rememberSaveable { mutableStateOf(false) }
    var cannotOpen by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        version = browserVersion(context)
        onPauseOrDispose {}
    }
    Page(stringResource(R.string.guard_browser_title)) {
        state.browserCheck?.let { check ->
            Notice(stringResource(R.string.guard_browser_confirmed, timeText(context, check.at)))
            if (check.browserVersion != version) Notice(stringResource(R.string.guard_browser_changed))
        }
        Body(stringResource(R.string.guard_browser_text))
        if (version == null) Notice(stringResource(R.string.guard_browser_missing), NoticeKind.PROBLEM)
        if (cannotOpen) Notice(stringResource(R.string.guard_browser_cannot_open), NoticeKind.PROBLEM)

        Body(stringResource(R.string.guard_browser_step_1))
        SelectionContainer {
            Text(stringResource(R.string.guard_browser_address), style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace)
        }
        Body(stringResource(R.string.guard_browser_step_1_look))
        SecondaryButton(stringResource(R.string.guard_browser_open), { cannotOpen = !open(context, launchIntent(context)) })
        Body(stringResource(R.string.guard_browser_step_2))
        SecondaryButton(stringResource(R.string.guard_browser_test), { cannotOpen = !open(context, testPage) })
        Body(stringResource(R.string.guard_browser_step_3))

        TickRow(stringResource(R.string.guard_browser_saw_policy), sawRules) { sawRules = it }
        TickRow(stringResource(R.string.guard_browser_saw_block), sawBlock) { sawBlock = it }
        TickRow(stringResource(R.string.guard_browser_saw_allowed), sawAllowed) { sawAllowed = it }
        Body(stringResource(R.string.guard_browser_failed))
        PrimaryButton(
            stringResource(R.string.guard_browser_confirm),
            onClick = {
                scope.launch {
                    setup.confirmBrowser(version)
                    navigator.back()
                }
            },
            enabled = version != null && sawRules && sawBlock && sawAllowed,
        )
    }
}

/** A name kept for examples, which nobody has a reason to allow. */
private val testPage = Intent(Intent.ACTION_VIEW, "https://example.com/".toUri()).setPackage(BrowserPolicy.VANADIUM)

private fun launchIntent(context: Context): Intent? = context.packageManager.getLaunchIntentForPackage(BrowserPolicy.VANADIUM)

private fun open(context: Context, intent: Intent?): Boolean = try {
    if (intent != null) context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    intent != null
} catch (e: ActivityNotFoundException) {
    Logs.warn("could not open the browser", e)
    false
}

private fun browserVersion(context: Context): String? = try {
    val browser = context.packageManager.getPackageInfo(BrowserPolicy.VANADIUM, PackageManager.PackageInfoFlags.of(0))
    browser.versionName.orEmpty().takeIf { browser.applicationInfo?.enabled == true }
} catch (_: PackageManager.NameNotFoundException) {
    null
}
