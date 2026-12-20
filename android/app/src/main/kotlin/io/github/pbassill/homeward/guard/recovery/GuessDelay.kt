package io.github.pbassill.homeward.guard.recovery

import kotlinx.serialization.Serializable

/**
 * How long to wait after wrong guesses. Time is counted on the clock that runs from boot and cannot be
 * changed. After a reboot that clock starts again from nothing, so the wait can only get longer, never shorter.
 *
 * @property failedAt that clock at the last wrong guess.
 */
@Serializable
data class GuessDelay(val failures: Int = 0, val failedAt: Long = 0) {
    fun remaining(elapsed: Long): Long {
        if (failures == 0) return 0
        val waited = if (elapsed >= failedAt) elapsed - failedAt else elapsed
        return (delayAfter(failures) - waited).coerceAtLeast(0)
    }

    fun afterFailure(elapsed: Long) = GuessDelay(minOf(failures + 1, MAX_COUNTED), elapsed)

    private fun delayAfter(count: Int): Long = minOf(FIRST_MILLIS shl (count - 1).coerceAtMost(16), LONGEST_MILLIS)
}

private const val FIRST_MILLIS = 5_000L
private const val LONGEST_MILLIS = 60 * 60_000L
private const val MAX_COUNTED = 1_000
