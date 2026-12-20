package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.FilterState
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.flow.StateFlow

/**
 * @property deviceOwner whether this phone can enforce anything at all.
 * @property filter what the internet rules are doing now, or null if that is not known.
 * @property policyVersion the version in force, or 0 if none has been applied.
 * @property released whether the parents have taken Homeward's control off this phone. It may still be in the family.
 */
data class GuardHealth(
    val deviceOwner: Boolean,
    val filter: FilterState?,
    val policyVersion: Long,
    val problems: Set<StatusProblem>,
    val released: Boolean = false,
)

enum class ApplyResult { APPLIED, NOT_NEWER, INVALID, FAILED }

sealed interface ReleaseResult {
    data object Released : ReleaseResult
    data class WrongCode(val retryAfterMillis: Long) : ReleaseResult

    /** Some protection could not be undone. [problems] says which. */
    data class Incomplete(val problems: Set<StatusProblem>) : ReleaseResult
}

/** The controls on a child phone. Owned by `guard/`. */
interface Guard {
    val health: StateFlow<GuardHealth>

    suspend fun apply(policy: Policy): ApplyResult

    /** Checks every protection again and puts back what is missing. */
    suspend fun recheck()

    /** Undoes everything. Works offline. */
    suspend fun release(recoveryCode: String): ReleaseResult
}

/** What only the operating system can say about this phone's set-up. */
interface DeviceOwnership {
    fun isDeviceOwner(): Boolean
}
