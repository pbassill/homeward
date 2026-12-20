package io.github.pbassill.homeward.link

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** Ends every retry wait at once, for when a network appears or an SOS begins. */
class Nudges {
    private val counter = MutableStateFlow(0)
    val count: Int get() = counter.value

    fun nudge() = counter.update { it + 1 }

    /** Waits [millis], or less if there has been a nudge after [since]. */
    suspend fun waitFor(millis: Long, since: Int) {
        withTimeoutOrNull(millis) { counter.first { it != since } }
    }

    /** Like [waitFor], but also ends when [other] returns. */
    suspend fun waitFor(millis: Long, since: Int, other: suspend () -> Unit): Unit = coroutineScope {
        val extra = launch { other() }
        val wait = launch { waitFor(millis, since) }
        select {
            extra.onJoin {}
            wait.onJoin {}
        }
        extra.cancel()
        wait.cancel()
    }
}
