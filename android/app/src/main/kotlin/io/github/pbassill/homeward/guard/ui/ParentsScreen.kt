package io.github.pbassill.homeward.guard.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.Navigator
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.guard.ManualSetting
import io.github.pbassill.homeward.guard.SetupState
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

/** The set-up wizard: what is true now, what is wrong, and the steps that only a person can do. */
@Composable
fun ParentsScreen(navigator: Navigator) = WithSetup(R.string.guard_parents_title) { setup -> Overview(setup, navigator) }

@Composable
private fun Overview(setup: GuardSetup, navigator: Navigator) {
    val guard = LocalGraph.current.guard
    val state by setup.setup.collectAsStateWithLifecycle()
    val health by guard.health.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    Page(stringResource(R.string.guard_parents_title)) {
        when {
            state.released -> {
                Notice(stringResource(R.string.guard_released_text))
                Notice(stringResource(R.string.guard_released_still_in_family), NoticeKind.PROBLEM)
                PrimaryButton(stringResource(R.string.guard_release_leave), { navigator.open(GuardRoutes.RELEASE) })
            }
            !health.deviceOwner -> Notice(stringResource(R.string.guard_not_owner), NoticeKind.PROBLEM)
            else -> {
                Body(stringResource(R.string.guard_parents_text))
                Internet(health, state)
                Steps(state, StatusProblem.WEB_FILTER_UNCONFIRMED !in health.problems, navigator)
                ProblemList(health)
                PrimaryButton(
                    stringResource(R.string.guard_check_again),
                    onClick = {
                        checking = true
                        scope.launch {
                            try {
                                guard.recheck()
                            } finally {
                                checking = false
                            }
                        }
                    },
                    busy = checking,
                )
                SecondaryButton(stringResource(R.string.guard_release_link), { navigator.open(GuardRoutes.RELEASE) }, danger = true)
            }
        }
    }
}

@Composable
private fun Internet(health: GuardHealth, state: SetupState) {
    val context = LocalContext.current
    Fact(stringResource(R.string.guard_internet), stringResource(textFor(health.filter)))
    state.internetChangesAt?.let { Fact(stringResource(R.string.guard_changes_at), timeText(context, it)) }
    state.installsOpenUntil?.let { Fact(stringResource(R.string.guard_installs_until), timeText(context, it)) }
}

@Composable
private fun Steps(state: SetupState, browserChecked: Boolean, navigator: Navigator) {
    SectionTitle(stringResource(R.string.guard_steps))
    Step(R.string.guard_recovery_title, state.recoverySaved) { navigator.open(GuardRoutes.RECOVERY) }
    Step(R.string.guard_manual_title, state.manualDone.containsAll(ManualSetting.entries)) { navigator.open(GuardRoutes.MANUAL) }
    Step(R.string.guard_browser_title, browserChecked) { navigator.open(GuardRoutes.BROWSER) }
    Step(R.string.guard_lockdown_title, state.lockedDown) { navigator.open(GuardRoutes.LOCK_DOWN) }
}

@Composable
private fun Step(title: Int, done: Boolean, open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = open),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(title), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(if (done) R.string.guard_step_done else R.string.guard_step_to_do),
            color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
    }
    HorizontalDivider()
}

@Composable
private fun ProblemList(health: GuardHealth) {
    SectionTitle(stringResource(R.string.guard_problems))
    if (health.problems.isEmpty()) Body(stringResource(R.string.guard_no_problems))
    health.problems.sorted().forEach { problem ->
        Notice(textFor(problem)?.let { stringResource(it) } ?: problem.name, NoticeKind.PROBLEM)
    }
}

internal fun timeText(context: Context, at: Long): String =
    DateUtils.formatDateTime(context, at, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE)
