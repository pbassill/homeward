package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.MediaUpload
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.core.protocol.MediaTrack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** A recording being made. [file] is plain, and is deleted as soon as the recording is finished. */
class Draft(val sosId: String, val track: MediaTrack, val seq: Int, val file: File)

/**
 * Numbers recordings, and hands them over to be sealed. The plain file is always deleted, whether or not
 * the sealed one could be kept.
 */
class SegmentKeeper(
    private val dir: File,
    private val state: SosState,
    private val upload: MediaUpload,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Deletes what a crash left behind. It was cut off in the middle, and nothing can play it. */
    fun purge() {
        for (file in dir.listFiles().orEmpty()) if (!file.delete()) Logs.warn("could not delete an unfinished recording")
    }

    /** Saves the next number before anything is recorded under this one, as PROTOCOL 8.4 demands. */
    fun next(sosId: String, track: MediaTrack): Draft {
        var seq = -1
        state.update(sosId) {
            seq = it.nextSeq[track.wire] ?: 0
            it.copy(nextSeq = it.nextSeq + (track.wire to seq + 1))
        }
        check(seq >= 0) { "this SOS is over" }
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("no folder to record in")
        return Draft(sosId, track, seq, File(dir, "$sosId-${track.wire}-$seq.mp4"))
    }

    /** @property hasContent whether anything was recorded at all. It is known before the recording is sealed. */
    class Keeping(val hasContent: Deferred<Boolean>, val job: Job)

    /**
     * Seals [draft] and deletes its plain file. [finish] returns once the file is complete, and says whether
     * it is any good. This goes on even if the part that recorded it is stopped.
     */
    fun keep(draft: Draft, startedAt: Long, finish: suspend () -> Boolean = { true }): Keeping {
        val hasContent = CompletableDeferred<Boolean>()
        val job = scope.launch(io) {
            try {
                val good = finish() && draft.file.length() > 0
                hasContent.complete(good)
                if (good) submit(draft, startedAt)
            } catch (e: IOException) {
                Logs.warn("a recording was lost", e)
            } catch (e: OutOfMemoryError) {
                Logs.warn("a recording was too big", e)
            } finally {
                hasContent.complete(false)
                discard(draft)
            }
        }
        return Keeping(hasContent, job)
    }

    fun discard(draft: Draft) {
        if (!draft.file.delete() && draft.file.exists()) Logs.warn("could not delete a plain recording")
    }

    private suspend fun submit(draft: Draft, startedAt: Long) {
        val plain = draft.file.readBytes()
        // From here on it is only in memory.
        discard(draft)
        if (plain.isEmpty()) return
        if (!upload.submit(draft.sosId, draft.track, draft.seq, startedAt, plain)) Logs.warn("there was no room for a recording")
    }
}
