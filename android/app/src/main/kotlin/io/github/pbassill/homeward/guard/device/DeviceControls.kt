package io.github.pbassill.homeward.guard.device

/** What a Device Owner can do, one step at a time, so that the rules about it can be tested without a phone. */
interface DeviceControls {
    fun isDeviceOwner(): Boolean
    fun canGrantSensors(): Boolean

    /** Gives this app [permission] so that nobody can take it away. Says whether the app has it now. */
    fun grant(permission: String): Boolean

    /** Lets Android's own settings decide about [permission] again. */
    fun ungrant(permission: String): Boolean

    fun turnLocationOn(): Boolean

    /** Sets the clock by the network. A wrong clock would make schedules wrong, and it is locked afterwards. */
    fun turnAutomaticTimeOn(): Boolean

    /** Returns whether it is now as asked, like every function below. */
    fun blockUninstall(blocked: Boolean): Boolean
    fun blockForceStop(blocked: Boolean): Boolean
    fun hasRestriction(restriction: String): Boolean
    fun setRestriction(restriction: String, on: Boolean): Boolean
    fun turnPrivateDnsOff(): Boolean
    fun resetPrivateDns(): Boolean
    fun isInstalled(packageName: String): Boolean

    /** Apps that somebody installed and can open, other than this one. */
    fun installedApps(): Set<String>

    /** Managed settings for another app. An empty map removes them. */
    fun setAppSettings(packageName: String, settings: Map<String, Any>): Boolean
    fun isExemptFromBatterySaving(): Boolean

    /** Gives up Device Owner. Everything else should be undone first. */
    fun clearDeviceOwner(): Boolean
}
