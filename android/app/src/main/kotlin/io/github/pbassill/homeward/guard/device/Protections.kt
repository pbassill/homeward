package io.github.pbassill.homeward.guard.device

import android.Manifest
import android.os.UserManager
import io.github.pbassill.homeward.core.protocol.StatusProblem

/** Everything a child phone is locked to. Calls, texts, the camera and sharing a location are never restricted. */
object Protections {
    /** In the order they are applied. [DeviceControls.turnPrivateDnsOff] comes before the one that locks it. */
    val restrictions = listOf(
        UserManager.DISALLOW_CAMERA_TOGGLE,
        UserManager.DISALLOW_MICROPHONE_TOGGLE,
        UserManager.DISALLOW_CONFIG_LOCATION,
        UserManager.DISALLOW_CONFIG_VPN,
        UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
        UserManager.DISALLOW_CONFIG_TETHERING,
        UserManager.DISALLOW_AIRPLANE_MODE,
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_USER_SWITCH,
        UserManager.DISALLOW_CONFIG_DATE_TIME,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
        UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
        UserManager.DISALLOW_AMBIENT_DISPLAY,
    )

    /** On except while parents have opened an install window. */
    const val INSTALLS = UserManager.DISALLOW_INSTALL_APPS

    /** Turns USB debugging off, so it comes last, as a step of its own. */
    const val DEBUGGING = UserManager.DISALLOW_DEBUGGING_FEATURES

    /** Location in all its parts first: Android locks the whole group once one of them is set. */
    val permissions = linkedMapOf(
        Manifest.permission.ACCESS_COARSE_LOCATION to StatusProblem.LOCATION_PERMISSION_MISSING,
        Manifest.permission.ACCESS_FINE_LOCATION to StatusProblem.LOCATION_PERMISSION_MISSING,
        Manifest.permission.ACCESS_BACKGROUND_LOCATION to StatusProblem.BACKGROUND_LOCATION_PERMISSION_MISSING,
        Manifest.permission.CAMERA to StatusProblem.CAMERA_PERMISSION_MISSING,
        Manifest.permission.RECORD_AUDIO to StatusProblem.MICROPHONE_PERMISSION_MISSING,
        Manifest.permission.POST_NOTIFICATIONS to StatusProblem.NOTIFICATION_PERMISSION_MISSING,
        Manifest.permission.SEND_SMS to StatusProblem.SMS_PERMISSION_MISSING,
    )

    /** GrapheneOS lets people take this from an app. Elsewhere it cannot be granted, and does not need to be. */
    const val NETWORK = Manifest.permission.INTERNET
}
