package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File

/** One frame of AAC, about 23 ms of sound. Every frame can be decoded without the one before. */
class AacFrame(val bytes: ByteArray, val timeMicros: Long)

/** The microphone. */
interface SoundSource : AutoCloseable {
    /** Waits a moment for the next frame. Null if there is none yet. Throws if the microphone has been lost. */
    suspend fun read(): AacFrame?

    /** Whether Android is giving us silence, for instance because the phone is on a call. */
    val silenced: Boolean

    /** Starts a file that this source's frames can be written to. */
    fun file(target: File): SoundFile
}

interface SoundFile {
    fun write(frame: AacFrame)

    /** Makes the file complete. */
    fun finish()

    /** Gives it up. Never throws. */
    fun abandon()
}

/** Records sound without a gap, in files of ten seconds, whether or not the camera works. */
class AudioPart(
    private val open: () -> SoundSource,
    private val keeper: SegmentKeeper,
    private val clock: Clock,
    private val problems: Problems,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SosPart {
    private class Segment(val draft: Draft, val file: SoundFile, val startedAt: Long, val startMicros: Long)

    override suspend fun run(session: SosSession, working: () -> Unit) = withContext(io) {
        open().use { source -> record(source, session, working) }
    }

    private suspend fun record(source: SoundSource, session: SosSession, working: () -> Unit) {
        var segment: Segment? = null
        var heardAt = clock.elapsed()
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val frame = source.read()
                if (frame == null) {
                    check(clock.elapsed() - heardAt < SILENCE_MILLIS) { "the microphone gives nothing" }
                    yield()
                    continue
                }
                heardAt = clock.elapsed()
                val current = segment
                if (current != null && frame.timeMicros - current.startMicros >= SEGMENT_MICROS) {
                    segment = null
                    finish(current)
                    working()
                    problems.set(StatusProblem.SOS_AUDIO_FAILED, source.silenced)
                }
                val into = segment ?: begin(session, source, frame).also { segment = it }
                into.file.write(frame)
            }
        } finally {
            // Whatever ended it, the last few seconds may be the ones that matter.
            segment?.let(::finish)
        }
    }

    private fun begin(session: SosSession, source: SoundSource, frame: AacFrame): Segment {
        val draft = keeper.next(session.sosId, MediaTrack.AUDIO)
        return Segment(draft, source.file(draft.file), clock.now(), frame.timeMicros)
    }

    private fun finish(segment: Segment) {
        try {
            segment.file.finish()
        } catch (e: Exception) {
            segment.file.abandon()
            keeper.discard(segment.draft)
            throw e
        }
        keeper.keep(segment.draft, segment.startedAt)
    }

    private companion object {
        const val SEGMENT_MICROS = 10_000_000L
        const val SILENCE_MILLIS = 5_000L
    }
}
