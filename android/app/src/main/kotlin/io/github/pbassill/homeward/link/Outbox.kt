package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.PayloadType
import io.github.pbassill.homeward.core.protocol.Retain
import io.github.pbassill.homeward.store.ItemFolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File

/** SOS envelopes have a lane, a connection and a retry loop of their own, so nothing can hold them up. */
@Serializable
enum class Lane { SOS, ORDINARY }

/** @property track a point on an SOS's path. The newest goes first, because it says where the child is now. */
@Serializable
data class OutboxItem(val lane: Lane, val track: Boolean, val queuedAt: Long, val envelope: Envelope)

/** Sealed envelopes waiting for the relay to accept them. Survives a restart, and works before the first unlock. */
class Outbox(dir: File, private val clock: Clock, problems: Problems) {
    private class Entry(val number: Long, val item: OutboxItem, val saved: Boolean, val expiresAt: Long?) {
        var notBefore = 0L
        val id get() = item.envelope.id
    }

    private val folder = ItemFolder(dir, OutboxItem.serializer(), problems)
    private val entries = LinkedHashMap<String, Entry>()
    private val refused = HashSet<String>()
    private var nextNumber = 1L
    private val pendingIds = MutableStateFlow(emptySet<String>())

    /** Envelope ids not yet accepted. */
    val pending = pendingIds.asStateFlow()

    /** Goes up whenever something is added, so that a sender can wait for work. */
    private val additions = MutableStateFlow(0)
    val added = additions.asStateFlow()

    init {
        for ((number, item) in folder.load()) {
            entries[item.envelope.id] = Entry(number, item, saved = true, expiresAt = null)
            nextNumber = number + 1
        }
        publish()
    }

    /** Returns false if it could not be saved. It is queued in memory all the same. */
    fun add(envelope: Envelope, type: PayloadType): Boolean = synchronized(this) {
        val item = OutboxItem(
            lane = if (type.isSos) Lane.SOS else Lane.ORDINARY,
            track = type == PayloadType.SOS_LOCATION,
            queuedAt = clock.now(),
            envelope = envelope,
        )
        if (envelope.retain != Retain.QUEUE && envelope.retain != Retain.LIVE) dropOlder(envelope)
        val live = envelope.retain == Retain.LIVE
        val number = nextNumber++
        val saved = !live && folder.put(number, item)
        entries[envelope.id] = Entry(number, item, saved, if (live) clock.elapsed() + LIVE_MILLIS else null)
        publish()
        additions.value++
        saved || live
    }

    /** The next envelope to send in [lane], or null if nothing is due. */
    fun next(lane: Lane): Envelope? = synchronized(this) {
        dropExpired()
        val due = entries.values.filter { it.item.lane == lane && it.notBefore <= clock.elapsed() }
        (due.firstOrNull { !it.item.track } ?: due.lastOrNull())?.item?.envelope
    }

    /** How long until something put off in [lane] is due, or null if nothing is waiting. */
    fun millisUntilDue(lane: Lane): Long? = synchronized(this) {
        entries.values.filter { it.item.lane == lane }.minOfOrNull { (it.notBefore - clock.elapsed()).coerceAtLeast(0) }
    }

    fun accepted(id: String) = remove(id)

    /** The relay will never take this one. */
    fun refused(id: String): Unit = synchronized(this) {
        refused += id
        remove(id)
    }

    fun wasRefused(id: String): Boolean = synchronized(this) { id in refused }

    /** Lets others in the lane go ahead for [millis]. */
    fun putOff(id: String, millis: Long): Unit = synchronized(this) {
        entries[id]?.notBefore = clock.elapsed() + millis
    }

    fun clear(): Unit = synchronized(this) {
        entries.clear()
        folder.clear()
        publish()
    }

    private fun remove(id: String): Unit = synchronized(this) {
        val entry = entries.remove(id) ?: return
        if (entry.saved) folder.remove(entry.number)
        publish()
    }

    /** Only the latest of a slot matters, so one that has not gone yet need not go at all. */
    private fun dropOlder(newer: Envelope) {
        entries.values.filter { it.item.envelope.retain == newer.retain && it.item.envelope.to == newer.to }
            .forEach { remove(it.id) }
    }

    /** Never drops an SOS. */
    private fun dropExpired() {
        val oldest = clock.now() - KEEP_MILLIS
        entries.values
            .filter { it.item.lane == Lane.ORDINARY }
            .filter { it.item.queuedAt < oldest || (it.expiresAt != null && it.expiresAt < clock.elapsed()) }
            .forEach {
                Logs.info("dropped an envelope that was never accepted")
                refused(it.id)
            }
    }

    private fun publish() {
        pendingIds.value = entries.keys.toSet()
    }

    private companion object {
        /** Live messages are about now. After this long they are only noise. */
        const val LIVE_MILLIS = 30_000L
        const val KEEP_MILLIS = 30L * 24 * 60 * 60 * 1000
    }
}
