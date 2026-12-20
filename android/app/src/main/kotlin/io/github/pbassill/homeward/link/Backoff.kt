package io.github.pbassill.homeward.link

import kotlin.random.Random

/** How long to wait before trying again: 5 seconds, doubling to 2 minutes, with jitter. Never over 5 during an SOS. */
class Backoff(private val random: Random = Random.Default) {
    private var failures = 0

    fun reset() {
        failures = 0
    }

    fun next(urgent: Boolean, atLeastMillis: Long? = null): Long {
        val ceiling = minOf(FIRST_MILLIS shl minOf(failures, 5), MAX_MILLIS)
        failures++
        if (urgent) return random.nextLong(1_000, FIRST_MILLIS + 1)
        val jittered = ceiling * 3 / 4 + random.nextLong(ceiling / 4 + 1)
        return maxOf(jittered, minOf(atLeastMillis ?: 0, MAX_MILLIS))
    }

    private companion object {
        const val FIRST_MILLIS = 5_000L
        const val MAX_MILLIS = 120_000L
    }
}
