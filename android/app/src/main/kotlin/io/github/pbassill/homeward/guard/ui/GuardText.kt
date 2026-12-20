package io.github.pbassill.homeward.guard.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.guard.GuardSetup
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Page

object GuardRoutes {
    const val PARENTS = "guard-parents"
    const val RECOVERY = "guard-recovery"
    const val MANUAL = "guard-manual"
    const val BROWSER = "guard-browser"
    const val LOCK_DOWN = "guard-lock-down"
    const val RELEASE = "guard-release"
}

/** Shows [content], or says plainly that this phone has no guard to set up. */
@Composable
internal fun WithSetup(@StringRes title: Int, content: @Composable (GuardSetup) -> Unit) {
    val setup = LocalGraph.current.guard as? GuardSetup
    if (setup != null) content(setup) else Page(stringResource(title)) { Body(stringResource(R.string.guard_not_available)) }
}

/** The recovery code is a secret, so the keyboard is asked not to learn it. */
@Composable
internal fun CodeField(state: TextFieldState) {
    OutlinedTextField(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.guard_recovery_field)) },
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
        ),
    )
}

@StringRes
internal fun textFor(filter: FilterState?): Int = when (filter) {
    FilterState.ON -> R.string.guard_internet_on
    FilterState.BLOCKED -> R.string.guard_internet_off
    FilterState.OFF -> R.string.guard_internet_unfiltered
    null -> R.string.guard_internet_unknown
}

/** Null for problems that belong to another part of the app. Those are shown by their code. */
@StringRes
internal fun textFor(problem: StatusProblem): Int? = when (problem) {
    StatusProblem.NOT_DEVICE_OWNER -> R.string.guard_problem_not_owner
    StatusProblem.SENSOR_GRANTS_NOT_ALLOWED -> R.string.guard_problem_sensor_grants
    StatusProblem.LOCATION_PERMISSION_MISSING -> R.string.guard_problem_location_permission
    StatusProblem.BACKGROUND_LOCATION_PERMISSION_MISSING -> R.string.guard_problem_background_location
    StatusProblem.CAMERA_PERMISSION_MISSING -> R.string.guard_problem_camera
    StatusProblem.MICROPHONE_PERMISSION_MISSING -> R.string.guard_problem_microphone
    StatusProblem.NOTIFICATION_PERMISSION_MISSING -> R.string.guard_problem_notifications
    StatusProblem.SMS_PERMISSION_MISSING -> R.string.guard_problem_sms
    StatusProblem.EXACT_ALARM_NOT_ALLOWED, StatusProblem.POLICY_ALARM_NOT_SET -> R.string.guard_problem_alarm
    StatusProblem.RESTRICTION_NOT_APPLIED -> R.string.guard_problem_restriction
    StatusProblem.UNINSTALL_NOT_BLOCKED -> R.string.guard_problem_uninstall
    StatusProblem.FORCE_STOP_NOT_BLOCKED -> R.string.guard_problem_force_stop
    StatusProblem.NOT_LOCKED_DOWN -> R.string.guard_problem_not_locked_down
    StatusProblem.RECOVERY_CODE_NOT_SAVED -> R.string.guard_problem_recovery
    StatusProblem.POLICY_INVALID -> R.string.guard_problem_policy
    StatusProblem.VPN_NOT_RUNNING -> R.string.guard_problem_vpn_off
    StatusProblem.VPN_NOT_ALWAYS_ON -> R.string.guard_problem_vpn_not_kept
    StatusProblem.VPN_LOCKDOWN_FAILED -> R.string.guard_problem_vpn_lockdown
    StatusProblem.PRIVATE_DNS_NOT_OFF -> R.string.guard_problem_private_dns
    StatusProblem.DNS_RESOLVER_UNREACHABLE -> R.string.guard_problem_resolver
    StatusProblem.WEB_FILTER_UNCONFIRMED -> R.string.guard_problem_web_unconfirmed
    StatusProblem.WEB_FILTER_NOT_APPLIED -> R.string.guard_problem_web_not_applied
    StatusProblem.WEB_LIST_TOO_LONG -> R.string.guard_problem_web_too_long
    StatusProblem.INSTALL_BLOCK_NOT_APPLIED -> R.string.guard_problem_installs
    StatusProblem.LOCATION_OFF -> R.string.guard_problem_location_off
    StatusProblem.BATTERY_OPTIMISED -> R.string.guard_problem_battery
    StatusProblem.MANAGED_NOTICE_HIDDEN -> R.string.guard_problem_notice_hidden
    StatusProblem.OTHER_BROWSER_INSTALLED -> R.string.guard_problem_other_browser
    else -> null
}
