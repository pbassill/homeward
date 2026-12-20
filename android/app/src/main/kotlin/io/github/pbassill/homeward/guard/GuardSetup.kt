package io.github.pbassill.homeward.guard

import kotlinx.coroutines.flow.StateFlow

/**
 * @property internetChangesAt when the internet next goes on or off by itself.
 * @property canRelease whether there is control to give up, and a code to do it with. It can be so without a family.
 */
data class SetupState(
    val active: Boolean = false,
    val recoverySaved: Boolean = false,
    val browserCheck: BrowserCheck? = null,
    val manualDone: Set<ManualSetting> = emptySet(),
    val lockedDown: Boolean = false,
    val released: Boolean = false,
    val internetChangesAt: Long? = null,
    val installsOpenUntil: Long? = null,
    val canRelease: Boolean = false,
)

sealed interface CodeResult {
    data object Right : CodeResult
    data class Wrong(val retryAfterMillis: Long) : CodeResult

    /** The code was right, but what it was for could not be done. */
    data object Failed : CodeResult
}

/** What the set-up screens on the child's phone can do. */
interface GuardSetup {
    val setup: StateFlow<SetupState>

    /**
     * Makes a new recovery code and returns it. This is the only time it can be seen. Returns null if one
     * has already been written down, or if it could not be saved.
     */
    suspend fun newRecoveryCode(): String?

    /** A parent has typed the new code back in. */
    suspend fun confirmRecoveryCode(typed: String): Boolean

    /** A parent has seen the browser block a site and lists the rules as in force. */
    suspend fun confirmBrowser(browserVersion: String?)

    suspend fun setManual(setting: ManualSetting, done: Boolean)

    /** The last step, which turns USB debugging off. False if it did not work, or the code has not been saved. */
    suspend fun lockDown(): Boolean

    /** Allows USB debugging again, so that a computer can update Homeward. */
    suspend fun undoLockDown(code: String): CodeResult
}
