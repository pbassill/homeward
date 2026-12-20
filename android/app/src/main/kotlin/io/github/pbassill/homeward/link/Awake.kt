package io.github.pbassill.homeward.link

import android.content.Context
import android.os.PowerManager

/** Keeps the processor awake for a moment, so that the phone does not fall asleep halfway through a message. */
class Awake(context: Context) {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homeward:link")
        .apply { setReferenceCounted(false) }

    /** Calling again starts the time again. */
    fun hold(millis: Long) = lock.acquire(millis)
}
