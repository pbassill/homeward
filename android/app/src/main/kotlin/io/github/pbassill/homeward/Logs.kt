package io.github.pbassill.homeward

import android.util.Log

/**
 * The only way this app logs. It takes fixed text and an error's type, never the error's own message,
 * which can quote a payload, an address or a key.
 */
object Logs {
    private const val TAG = "Homeward"

    fun info(event: String) {
        Log.i(TAG, event)
    }

    fun warn(event: String, error: Throwable? = null) {
        Log.w(TAG, if (error == null) event else "$event (${error.javaClass.simpleName})")
    }
}
