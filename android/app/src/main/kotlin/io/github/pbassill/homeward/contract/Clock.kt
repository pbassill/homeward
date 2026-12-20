package io.github.pbassill.homeward.contract

/** Time, so that tests can control it. */
interface Clock {
    /** Wall-clock Unix milliseconds. Can jump when the date is corrected. */
    fun now(): Long

    /** Milliseconds since boot, including sleep. Never jumps. Use it to measure how long something took. */
    fun elapsed(): Long
}
