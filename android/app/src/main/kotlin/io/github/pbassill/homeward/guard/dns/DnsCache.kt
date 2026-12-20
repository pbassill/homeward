package io.github.pbassill.homeward.guard.dns

/** Recent answers, for no longer than their owners allow. It is only ever in memory, because it shows what was visited. */
internal class DnsCache(private val elapsed: () -> Long, private val maxEntries: Int = 1_000) {
    private class Entry(val answer: ByteArray, val savedAt: Long, val expiresAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Entry>) = size > maxEntries
    }

    val size: Int get() = synchronized(entries) { entries.size }

    fun get(key: String): ByteArray? {
        val now = elapsed()
        val entry = synchronized(entries) {
            val found = entries[key] ?: return null
            if (now >= found.expiresAt) entries.remove(key)
            found
        }
        if (now >= entry.expiresAt) return null
        return DnsWire.aged(entry.answer, (now - entry.savedAt) / 1000)
    }

    fun put(key: String, answer: ByteArray) {
        val seconds = DnsWire.lifetimeSeconds(answer)
        if (seconds <= 0 || answer.size > MAX_ANSWER_BYTES) return
        val now = elapsed()
        synchronized(entries) { entries[key] = Entry(answer, now, now + seconds * 1000) }
    }

    fun clear() = synchronized(entries) { entries.clear() }

    private companion object {
        const val MAX_ANSWER_BYTES = 4_096
    }
}
