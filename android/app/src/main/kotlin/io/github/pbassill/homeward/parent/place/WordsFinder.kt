package io.github.pbassill.homeward.parent.place

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What was answered, and the one position that it is about. */
data class WordsAnswer(val about: Point, val result: WordsResult) {
    /** The answer for [place], or null if it is about somewhere else. Words for an old place would send help there. */
    fun at(place: Point): WordsResult? = result.takeIf { Geo.metresBetween(about, place) <= SAME_PLACE_METRES }

    private companion object {
        /** A phone lying still wanders by this much. */
        const val SAME_PLACE_METRES = 5.0
    }
}

/**
 * Keeps requests to what3words few: one at a time, not more often than every [MIN_GAP_MILLIS], and none
 * for a place that already has its words. One for the whole app, so that opening a screen again does not
 * start the count again.
 */
class WordsFinder(private val clock: Clock, private val ask: suspend (Point, key: String) -> WordsResult) {
    private val lock = Mutex()
    private val latest = MutableStateFlow<WordsAnswer?>(null)
    val answer = latest.asStateFlow()

    private var lastAsked: Long? = null
    private var refusedKey: String? = null

    suspend fun find(place: Point, key: String): Unit = lock.withLock {
        if (latest.value?.at(place) is WordsResult.Words) return
        if (key == refusedKey) {
            latest.value = WordsAnswer(place, WordsResult.KeyRefused)
            return
        }
        lastAsked?.let { delay(it + MIN_GAP_MILLIS - clock.elapsed()) }
        lastAsked = clock.elapsed()
        val result = try {
            ask(place, key)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // This runs beside an SOS, and must never take the screen down with it.
            Logs.warn("what3words failed", e)
            WordsResult.Unavailable
        }
        if (result == WordsResult.KeyRefused) refusedKey = key
        latest.value = WordsAnswer(place, result)
    }

    /** The parent has changed the key, so an earlier refusal says nothing about it. */
    fun forget() {
        refusedKey = null
        latest.value = null
    }

    companion object {
        const val MIN_GAP_MILLIS = 10_000L
    }
}
