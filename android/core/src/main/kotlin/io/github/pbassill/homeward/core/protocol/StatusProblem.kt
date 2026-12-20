package io.github.pbassill.homeward.core.protocol

/**
 * Things a child phone reports as not right. The enum name is the code on the wire, so never
 * rename one. Receivers show codes they do not know as written.
 */
enum class StatusProblem {
    // Device owner and permissions
    NOT_DEVICE_OWNER,
    SENSOR_GRANTS_NOT_ALLOWED,
    LOCATION_PERMISSION_MISSING,
    BACKGROUND_LOCATION_PERMISSION_MISSING,
    CAMERA_PERMISSION_MISSING,
    MICROPHONE_PERMISSION_MISSING,
    NOTIFICATION_PERMISSION_MISSING,
    MANAGED_NOTICE_HIDDEN,
    SMS_PERMISSION_MISSING,
    EXACT_ALARM_NOT_ALLOWED,
    RESTRICTION_NOT_APPLIED,
    UNINSTALL_NOT_BLOCKED,
    FORCE_STOP_NOT_BLOCKED,
    NOT_LOCKED_DOWN,
    RECOVERY_CODE_NOT_SAVED,

    // Internet schedule and web filter
    POLICY_INVALID,
    POLICY_ALARM_NOT_SET,
    VPN_NOT_RUNNING,
    VPN_NOT_ALWAYS_ON,
    VPN_LOCKDOWN_FAILED,
    PRIVATE_DNS_NOT_OFF,
    DNS_RESOLVER_UNREACHABLE,
    WEB_FILTER_UNCONFIRMED,
    WEB_FILTER_NOT_APPLIED,
    WEB_LIST_TOO_LONG,
    INSTALL_BLOCK_NOT_APPLIED,
    OTHER_BROWSER_INSTALLED,

    // Being found and being heard
    LOCATION_OFF,
    LOCATION_NO_FIX,
    BATTERY_OPTIMISED,
    BATTERY_SAVER_ON,
    CLOCK_WRONG,
    SOS_AUDIO_FAILED,
    SOS_VIDEO_FAILED,
    SOS_SMS_FAILED,
    SOS_NOT_RECEIVED_BY_RELAY,
    RELAY_STORAGE_FULL,
    ROSTER_OUT_OF_DATE,

    // Storage
    STORAGE_LOW,
    STORAGE_DAMAGED,
    KEYS_UNAVAILABLE;

    companion object {
        fun of(code: String): StatusProblem? = entries.firstOrNull { it.name == code }
    }
}
