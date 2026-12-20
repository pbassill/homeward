package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * Runs a loop that must never end. An error nobody foresaw is logged and the loop begins again, because
 * a worker that has quietly died is a lost SOS.
 */
internal suspend fun keepRunning(name: String, loop: suspend () -> Unit) {
    while (true) {
        try {
            loop()
            return
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Logs.warn("$name was cancelled from inside; starting it again", e)
        } catch (e: Exception) {
            Logs.warn("$name failed; starting it again", e)
        }
        delay(RESTART_MILLIS)
    }
}

private const val RESTART_MILLIS = 2_000L
