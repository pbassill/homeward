package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.UploadBacklog
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.protocol.MediaSegmentInfo
import io.github.pbassill.homeward.core.protocol.MediaTrack
import java.io.File
import java.io.IOException

/**
 * Sealed segments waiting to be uploaded. The file name says which segment it is. When room runs out the
 * oldest video goes first. Sound and photos go only to make room for newer sound and photos.
 */
class SegmentFiles(
    private val dir: File,
    private val maxBytes: Long = 2L * 1024 * 1024 * 1024,
    private val freeBytes: () -> Long = { dir.usableSpace },
) {
    class Segment internal constructor(internal val file: File, val info: MediaSegmentInfo) {
        val name: String get() = file.name
        val size: Long get() = file.length()
    }

    /** How many segments have been thrown away for lack of room since the process started. */
    @Volatile
    var dropped = 0
        private set

    init {
        dir.mkdirs()
        // A draft is a write that was cut off by a crash.
        dir.listFiles { file -> file.name.endsWith(DRAFT) }.orEmpty().forEach { it.delete() }
    }

    /** [wrappedKey] is for sealing it again under another number. Without it the segment can still be sent. */
    fun save(info: MediaSegmentInfo, frame: ByteArray, wrappedKey: ByteArray?): Boolean = synchronized(this) {
        if (!makeRoom(info.track, frame.size.toLong())) {
            dropped++
            return false
        }
        val target = File(dir, nameOf(info))
        val draft = File(dir, target.name + DRAFT)
        try {
            if (wrappedKey != null) keyFile(target).writeBytes(wrappedKey)
            draft.outputStream().use {
                it.write(frame)
                it.fd.sync()
            }
            if (!draft.renameTo(target)) throw IOException("could not rename")
            true
        } catch (e: IOException) {
            Logs.warn("could not save a segment", e)
            draft.delete()
            keyFile(target).delete()
            dropped++
            false
        }
    }

    fun oldestFirst(): List<Segment> =
        dir.listFiles { file -> file.name.endsWith(SEALED) }.orEmpty()
            .mapNotNull(::parse)
            .sortedWith(compareBy({ it.info.startedAt }, { it.info.seq }))

    fun exists(segment: Segment): Boolean = segment.file.exists()

    fun read(segment: Segment): ByteArray? = readOrNull(segment.file)

    fun readKey(segment: Segment): ByteArray? = readOrNull(keyFile(segment.file))

    fun delete(segment: Segment): Unit = synchronized(this) {
        if (!segment.file.delete() && segment.file.exists()) Logs.warn("could not delete a segment")
        keyFile(segment.file).delete()
    }

    fun clear() = dir.listFiles().orEmpty().forEach { it.delete() }

    fun backlog(): UploadBacklog = oldestFirst().let { all -> UploadBacklog(all.size, all.sumOf { it.size }, dropped) }

    /** Returns false if this is more than we allow ourselves, and nothing may go to make room for it. */
    private fun makeRoom(track: MediaTrack, bytes: Long): Boolean {
        val all = oldestFirst()
        val video = all.filter { it.info.track == MediaTrack.AV }
        val victims = if (track == MediaTrack.AV) video else video + (all - video.toSet())
        val mayGo = victims.sumOf { it.size }
        val over = all.sumOf { it.size } + bytes - maxBytes
        if (over > mayGo) return false
        val floor = if (track == MediaTrack.AV) VIDEO_LEAVES_FREE else SOUND_LEAVES_FREE
        // On a phone that is full of other things, deleting what we have would not be enough. Then it is kept, and
        // the new one is written if it can be.
        val short = (floor + bytes - freeBytes()).takeIf { it <= mayGo } ?: 0
        var toFree = maxOf(over, short)
        for (victim in victims) {
            if (toFree <= 0) break
            toFree -= victim.size
            delete(victim)
            dropped++
        }
        return true
    }

    private fun readOrNull(file: File): ByteArray? = try {
        if (file.isFile) file.readBytes() else null
    } catch (e: IOException) {
        Logs.warn("could not read a segment", e)
        null
    }

    private fun keyFile(segment: File) = File(dir, segment.name.removeSuffix(SEALED) + ".key")

    private fun nameOf(info: MediaSegmentInfo): String =
        listOf(info.family, info.device, info.sosId, info.track.wire, info.seq, info.startedAt).joinToString(".") + SEALED

    private fun parse(file: File): Segment? {
        val parts = file.name.removeSuffix(SEALED).split('.')
        if (parts.size != 6) return null
        val track = MediaTrack.of(parts[3]) ?: return null
        val seq = parts[4].toIntOrNull() ?: return null
        val startedAt = parts[5].toLongOrNull() ?: return null
        return try {
            Segment(file, MediaSegmentInfo(parts[0], parts[1], parts[2], track, seq, startedAt))
        } catch (_: ProtocolException) {
            null
        }
    }

    private companion object {
        const val SEALED = ".sealed"
        const val DRAFT = ".draft"

        /** The rest of the app needs a little room too, above all to save an SOS. Sound may go further than video. */
        const val VIDEO_LEAVES_FREE = 20L * 1024 * 1024
        const val SOUND_LEAVES_FREE = 2L * 1024 * 1024
    }
}
