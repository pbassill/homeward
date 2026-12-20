package io.github.pbassill.homeward.parent

import androidx.annotation.StringRes
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.SirenTest
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.Fact
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import io.github.pbassill.homeward.ui.SectionTitle
import kotlinx.coroutines.launch

/** Looks again each time the screen comes back, as it does from a settings page. */
@Composable
fun rememberHealth(): List<Finding> {
    val parts = parentParts()
    val check = remember(parts) { HealthCheck(parts.app, parts.alertNotices) }
    var findings by remember(check) { mutableStateOf(check.look()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { findings = check.look() }
    return findings
}

@Composable
fun HealthScreen() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val problems by LocalGraph.current.problems.current.collectAsStateWithLifecycle()
    var cannotOpen by remember { mutableStateOf(false) }
    Page(stringResource(R.string.parent_health_title)) {
        Body(stringResource(R.string.parent_health_text))
        if (cannotOpen) Notice(stringResource(R.string.parent_health_cannot_open), NoticeKind.PROBLEM)
        RoundTrip()
        HorizontalDivider()
        SirenTest()
        HorizontalDivider()
        rememberHealth().forEach { finding ->
            val (label, why) = finding.item.text
            Fact(stringResource(label), stringResource(finding.health.text))
            if (finding.health != Health.GOOD) {
                Notice(stringResource(why), NoticeKind.PROBLEM)
                finding.fix?.let { fix ->
                    SecondaryButton(stringResource(R.string.open_settings), { cannotOpen = !context.tryToOpen(fix) })
                }
            }
            HorizontalDivider()
        }
        if (problems.isNotEmpty()) {
            SectionTitle(stringResource(R.string.parent_health_this_phone))
            problems.forEach { Notice(problemText(resources, it.name), NoticeKind.PROBLEM) }
        }
        Body(stringResource(R.string.parent_health_unproven))
    }
}

/** Asks the relay something and waits for its answer. "Connected" alone could be a few minutes old. */
@Composable
private fun RoundTrip() {
    val link = LocalGraph.current.link
    var attempt by remember { mutableIntStateOf(0) }
    var works by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(attempt) {
        works = null
        works = link.checkRoundTrip()
    }
    val answer = when (works) {
        null -> R.string.parent_health_checking
        true -> R.string.parent_health_good
        false -> R.string.parent_health_bad_word
    }
    Fact(stringResource(R.string.parent_health_relay), stringResource(answer))
    if (works == false) Notice(stringResource(R.string.parent_health_relay_bad), NoticeKind.PROBLEM)
    if (works != null) SecondaryButton(stringResource(R.string.parent_health_again), { attempt++ })
}

@Composable
private fun SirenTest() {
    val alerts = parentParts().alerts
    val scope = rememberCoroutineScope()
    var playing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf(SirenTest.PLAYED) }
    Body(stringResource(R.string.parent_siren_test_text))
    PrimaryButton(
        stringResource(R.string.parent_siren_test),
        {
            playing = true
            scope.launch {
                try {
                    result = alerts.testSiren(SIREN_TEST_MILLIS)
                } finally {
                    playing = false
                }
            }
        },
        busy = playing,
    )
    when (result) {
        SirenTest.PLAYED -> Unit
        SirenTest.FAILED -> Notice(stringResource(R.string.parent_siren_failed), NoticeKind.PROBLEM)
        SirenTest.MUTED -> Notice(stringResource(R.string.parent_siren_muted), NoticeKind.PROBLEM)
    }
}

private const val SIREN_TEST_MILLIS = 3_000L

@get:StringRes
private val Health.text: Int
    get() = when (this) {
        Health.GOOD -> R.string.parent_health_good
        Health.BAD -> R.string.parent_health_bad_word
        Health.NOT_CONFIRMED -> R.string.parent_health_not_confirmed
    }

/** What it is, and what goes wrong without it. */
private val HealthItem.text: Pair<Int, Int>
    get() = when (this) {
        HealthItem.NOTIFICATIONS -> R.string.parent_health_notifications to R.string.parent_health_notifications_why
        HealthItem.SOS_CHANNEL -> R.string.parent_health_channel to R.string.parent_health_channel_why
        HealthItem.FULL_SCREEN -> R.string.parent_health_full_screen to R.string.parent_health_full_screen_why
        HealthItem.DO_NOT_DISTURB -> R.string.parent_health_dnd to R.string.parent_health_dnd_why
        HealthItem.ALARMS_IN_DND -> R.string.parent_health_dnd_alarms to R.string.parent_health_dnd_alarms_why
        HealthItem.TOTAL_SILENCE -> R.string.parent_health_silence to R.string.parent_health_silence_why
        HealthItem.BATTERY -> R.string.parent_health_battery to R.string.parent_health_battery_why
        HealthItem.BACKGROUND -> R.string.parent_health_background to R.string.parent_health_background_why
        HealthItem.EXACT_ALARMS -> R.string.parent_health_alarms to R.string.parent_health_alarms_why
    }
