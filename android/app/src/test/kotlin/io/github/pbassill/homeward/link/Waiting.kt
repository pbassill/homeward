package io.github.pbassill.homeward.link

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** For tests that talk to a server over a real socket, where virtual time is no help. */
suspend fun waitUntil(what: String, condition: () -> Boolean) {
    try {
        withTimeout(20_000) { while (!condition()) delay(10) }
    } catch (e: TimeoutCancellationException) {
        throw AssertionError("gave up waiting until $what", e)
    }
}
