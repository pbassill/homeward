package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.store.ItemFolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File

/**
 * Envelopes that have arrived and been saved, still sealed, but not dealt with. Most wait for the first
 * unlock after a reboot, when the keys to read them become available.
 */
class HeldEnvelopes(dir: File, problems: Problems) {
    @Serializable
    private data class Saved(val envelope: Envelope, val receivedAt: Long)

    class Entry internal constructor(internal val number: Long, val envelope: Envelope, val receivedAt: Long) {
        /** Counted since the process started. */
        var attempts = 0
    }

    private val folder = ItemFolder(dir, Saved.serializer(), problems)
    private val entries = LinkedHashMap<String, Entry>()
    private val size = MutableStateFlow(0)
    val count = size.asStateFlow()

    init {
        folder.load().forEach { (number, saved) -> entries[saved.envelope.id] = Entry(number, saved.envelope, saved.receivedAt) }
        size.value = entries.size
    }

    fun all(): List<Entry> = synchronized(this) { entries.values.toList() }

    fun add(envelope: Envelope, receivedAt: Long): Boolean = synchronized(this) {
        if (envelope.id in entries) return true
        val number = (entries.values.lastOrNull()?.number ?: 0) + 1
        if (!folder.put(number, Saved(envelope, receivedAt))) return false
        entries[envelope.id] = Entry(number, envelope, receivedAt)
        size.value = entries.size
        true
    }

    fun remove(entry: Entry): Unit = synchronized(this) {
        if (entries.remove(entry.envelope.id) != null) folder.remove(entry.number)
        size.value = entries.size
    }

    fun clear(): Unit = synchronized(this) {
        entries.clear()
        folder.clear()
        size.value = 0
    }
}
