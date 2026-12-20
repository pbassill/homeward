package io.github.pbassill.homeward.guard

import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.web.WebAllowList
import io.github.pbassill.homeward.guard.recovery.CodeHash
import io.github.pbassill.homeward.guard.recovery.GuessDelay
import kotlinx.serialization.Serializable

/** What the guard remembers. It is readable before the first unlock, so that a reboot does not lift a rule. */
@Serializable
data class GuardState(
    val policy: Policy? = null,
    val lastGoodSites: SavedSites? = null,
    val recovery: CodeHash? = null,
    /** A parent has typed the code back in, which shows that they wrote it down. */
    val recoverySaved: Boolean = false,
    val guesses: GuessDelay = GuessDelay(),
    val browserCheck: BrowserCheck? = null,
    val manualDone: Set<ManualSetting> = emptySet(),
    val lockedDown: Boolean = false,
    /** Until then a computer may install a new version of Homeward. Set by the recovery code, and never made longer. */
    val updatesUntil: Long? = null,
    val release: ReleaseProgress = ReleaseProgress.NONE,
) {
    /** Holds phone numbers and sites, which must not reach a log by accident. */
    override fun toString(): String = "GuardState(policy=${policy?.version})"
}

@Serializable
data class SavedSites(val allow: List<String>, val block: List<String>) {
    fun toList() = WebAllowList(allow, block)

    override fun toString(): String = "SavedSites(${allow.size})"

    companion object {
        fun of(list: WebAllowList) = SavedSites(list.allow, list.block)
    }
}

/** A parent has seen with their own eyes that the browser obeys. [browserVersion] is the one they saw. */
@Serializable
data class BrowserCheck(val at: Long, val browserVersion: String?)

enum class ReleaseProgress {
    NONE,

    /** The right code was given. If the app stops now, it carries on by itself the next time it starts. */
    STARTED,

    /** Something could not be undone. The next try gives up Device Owner whatever is left. */
    INCOMPLETE,
    DONE,
}

/** GrapheneOS settings that no app can make or check, so a parent does them by hand. */
enum class ManualSetting {
    SCREEN_LOCK, LOCK_SOUND_OFF, NO_DURESS_PIN, AUTO_REBOOT, NETWORK_LOCATION, WIFI_STAYS_ON, USB_PORT, HOMEWARD_NETWORK, UPDATES,
}
