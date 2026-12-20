package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.core.encoding.Ids
import java.io.File
import java.io.IOException

/**
 * Remembers which envelopes have been dealt with, for a little over the 30 days the protocol asks for.
 * A line lost in a crash means one message is handled twice, which handlers must allow for anyway.
 */
class ProcessedIds(private val file: File, private val clock: Clock) {
    private val seen = LinkedHashMap<String, Long>()

    init {
        load()
    }

    operator fun contains(id: String): Boolean = synchronized(this) { id in seen }

    /** [persist] is false for live messages, which the relay never sends again after a restart. */
    fun add(id: String, persist: Boolean): Unit = synchronized(this) {
        val now = clock.now()
        if (seen.put(id, now) != null || !persist) return
        try {
            file.appendText("$id $now\n")
        } catch (e: IOException) {
            Logs.warn("could not save a processed id", e)
        }
    }

    fun clear(): Unit = synchronized(this) {
        seen.clear()
        file.delete()
    }

    private fun load() {
        file.parentFile?.mkdirs()
        if (!file.isFile) return
        try {
            val oldest = clock.now() - KEEP_MILLIS
            var lines = 0
            file.forEachLine { line ->
                lines++
                val at = line.substringAfter(' ', "").toLongOrNull()
                val id = line.substringBefore(' ')
                if (at != null && at >= oldest && Ids.isValid(id)) seen[id] = at
            }
            if (lines > seen.size * 5 / 4 + 100) rewrite()
        } catch (e: IOException) {
            Logs.warn("could not read processed ids", e)
        }
    }

    private fun rewrite() {
        val draft = File(file.path + ".new")
        draft.writeText(seen.entries.joinToString("") { (id, at) -> "$id $at\n" })
        if (!draft.renameTo(file)) Logs.warn("could not tidy processed ids")
    }

    private companion object {
        const val KEEP_MILLIS = 35L * 24 * 60 * 60 * 1000
    }
}
