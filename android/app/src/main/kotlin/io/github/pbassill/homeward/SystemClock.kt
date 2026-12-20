package io.github.pbassill.homeward

import io.github.pbassill.homeward.contract.Clock

object SystemClock : Clock {
    override fun now(): Long = System.currentTimeMillis()

    override fun elapsed(): Long = android.os.SystemClock.elapsedRealtime()
}
