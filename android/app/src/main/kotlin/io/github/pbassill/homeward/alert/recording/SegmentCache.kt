package io.github.pbassill.homeward.alert.recording

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

sealed interface Content {
    class Ready(val bytes: ByteArray) : Content
    data object Coming : Content

    /** It will never play: damaged, refused, or failed too often. */
    data object Lost : Content
}

/**
 * Downloads segments and keeps the last few opened ones, in memory only: a child's recording is never
 * written to this phone unless a parent saves it. Everything here runs on one thread, that of [scope].
 */
class SegmentCache(private val media: MediaDownload, private val clock: Clock, private val scope: CoroutineScope) {
    private class Entry(var content: Content = Content.Coming, var failures: Int = 0, var notBefore: Long = 0, var loading: Boolean = false)

    private val entries = LinkedHashMap<MediaItem, Entry>()

    /** Starts the download if need be, and says how it stands. Ask again later for [Content.Coming]. */
    fun request(item: MediaItem): Content {
        // Taking it out and putting it back keeps the least recently wanted one first.
        val entry = entries.remove(item) ?: Entry()
        entries[item] = entry
        if (entry.content == Content.Coming && !entry.loading && clock.elapsed() >= entry.notBefore && loading() < MAX_AT_ONCE) {
            entry.loading = true
            scope.launch { load(item, entry) }
        }
        return entry.content
    }

    /** Lets segments that were given up on be tried again. */
    fun forgetLost() {
        entries.values.removeAll { it.content == Content.Lost }
    }

    private fun loading() = entries.values.count { it.loading }

    private suspend fun load(item: MediaItem, entry: Entry) {
        try {
            entry.content = Content.Ready(media.open(item))
            makeRoom(item)
        } catch (e: LinkException) {
            Logs.warn("a segment could not be opened", e)
            entry.failures++
            entry.notBefore = clock.elapsed() + RETRY_MILLIS
            val hopeless = e.reason == LinkException.Reason.DAMAGED || e.reason == LinkException.Reason.REFUSED
            if (hopeless || entry.failures >= MAX_FAILURES) entry.content = Content.Lost
        } finally {
            entry.loading = false
        }
    }

    private fun makeRoom(keep: MediaItem) {
        var bytes = entries.values.sumOf { it.size }
        val oldest = entries.entries.iterator()
        while (bytes > MAX_BYTES && oldest.hasNext()) {
            val (item, entry) = oldest.next()
            if (item == keep || entry.size == 0L) continue
            bytes -= entry.size
            oldest.remove()
        }
    }

    private val Entry.size: Long get() = (content as? Content.Ready)?.bytes?.size?.toLong() ?: 0

    companion object {
        const val RETRY_MILLIS = 3_000L
        const val MAX_FAILURES = 5
        private const val MAX_AT_ONCE = 3
        private const val MAX_BYTES = 48L * 1024 * 1024
    }
}
