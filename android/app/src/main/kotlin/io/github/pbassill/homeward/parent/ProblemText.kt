package io.github.pbassill.homeward.parent

import android.content.res.Resources
import androidx.annotation.StringRes
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.core.protocol.StatusProblem

/** What a problem on a phone means for a parent. A code from a newer version is shown as it was written. */
fun problemText(resources: Resources, code: String): String =
    StatusProblem.of(code)?.let { resources.getString(textFor(it)) } ?: resources.getString(R.string.parent_problem_unknown, code)

@StringRes
private fun textFor(problem: StatusProblem): Int = when (problem) {
    StatusProblem.NOT_DEVICE_OWNER -> R.string.parent_problem_not_device_owner
    StatusProblem.SENSOR_GRANTS_NOT_ALLOWED -> R.string.parent_problem_sensor_grants_not_allowed
    StatusProblem.LOCATION_PERMISSION_MISSING -> R.string.parent_problem_location_permission_missing
    StatusProblem.BACKGROUND_LOCATION_PERMISSION_MISSING -> R.string.parent_problem_background_location_permission_missing
    StatusProblem.CAMERA_PERMISSION_MISSING -> R.string.parent_problem_camera_permission_missing
    StatusProblem.MICROPHONE_PERMISSION_MISSING -> R.string.parent_problem_microphone_permission_missing
    StatusProblem.NOTIFICATION_PERMISSION_MISSING -> R.string.parent_problem_notification_permission_missing
    StatusProblem.SMS_PERMISSION_MISSING -> R.string.parent_problem_sms_permission_missing
    StatusProblem.EXACT_ALARM_NOT_ALLOWED -> R.string.parent_problem_exact_alarm_not_allowed
    StatusProblem.RESTRICTION_NOT_APPLIED -> R.string.parent_problem_restriction_not_applied
    StatusProblem.UNINSTALL_NOT_BLOCKED -> R.string.parent_problem_uninstall_not_blocked
    StatusProblem.FORCE_STOP_NOT_BLOCKED -> R.string.parent_problem_force_stop_not_blocked
    StatusProblem.NOT_LOCKED_DOWN -> R.string.parent_problem_not_locked_down
    StatusProblem.RECOVERY_CODE_NOT_SAVED -> R.string.parent_problem_recovery_code_not_saved
    StatusProblem.POLICY_INVALID -> R.string.parent_problem_policy_invalid
    StatusProblem.POLICY_ALARM_NOT_SET -> R.string.parent_problem_policy_alarm_not_set
    StatusProblem.VPN_NOT_RUNNING -> R.string.parent_problem_vpn_not_running
    StatusProblem.VPN_NOT_ALWAYS_ON -> R.string.parent_problem_vpn_not_always_on
    StatusProblem.VPN_LOCKDOWN_FAILED -> R.string.parent_problem_vpn_lockdown_failed
    StatusProblem.PRIVATE_DNS_NOT_OFF -> R.string.parent_problem_private_dns_not_off
    StatusProblem.DNS_RESOLVER_UNREACHABLE -> R.string.parent_problem_dns_resolver_unreachable
    StatusProblem.WEB_FILTER_UNCONFIRMED -> R.string.parent_problem_web_filter_unconfirmed
    StatusProblem.WEB_FILTER_NOT_APPLIED -> R.string.parent_problem_web_filter_not_applied
    StatusProblem.WEB_LIST_TOO_LONG -> R.string.parent_problem_web_list_too_long
    StatusProblem.INSTALL_BLOCK_NOT_APPLIED -> R.string.parent_problem_install_block_not_applied
    StatusProblem.LOCATION_OFF -> R.string.parent_problem_location_off
    StatusProblem.LOCATION_NO_FIX -> R.string.parent_problem_location_no_fix
    StatusProblem.BATTERY_OPTIMISED -> R.string.parent_problem_battery_optimised
    StatusProblem.BATTERY_SAVER_ON -> R.string.parent_problem_battery_saver_on
    StatusProblem.CLOCK_WRONG -> R.string.parent_problem_clock_wrong
    StatusProblem.SOS_AUDIO_FAILED -> R.string.parent_problem_sos_audio_failed
    StatusProblem.SOS_VIDEO_FAILED -> R.string.parent_problem_sos_video_failed
    StatusProblem.SOS_SMS_FAILED -> R.string.parent_problem_sos_sms_failed
    StatusProblem.SOS_NOT_RECEIVED_BY_RELAY -> R.string.parent_problem_sos_not_received_by_relay
    StatusProblem.STORAGE_LOW -> R.string.parent_problem_storage_low
    StatusProblem.STORAGE_DAMAGED -> R.string.parent_problem_storage_damaged
    StatusProblem.KEYS_UNAVAILABLE -> R.string.parent_problem_keys_unavailable
    StatusProblem.MANAGED_NOTICE_HIDDEN -> R.string.parent_problem_managed_notice_hidden
    StatusProblem.OTHER_BROWSER_INSTALLED -> R.string.parent_problem_other_browser_installed
    StatusProblem.RELAY_STORAGE_FULL -> R.string.parent_problem_relay_storage_full
    StatusProblem.ROSTER_OUT_OF_DATE -> R.string.parent_problem_roster_out_of_date
}
