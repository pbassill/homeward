package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.core.protocol.MediaTrack
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** A camera that is ready to record. */
interface VideoCamera {
    /** May be called as soon as the take before has been told to stop. */
    suspend fun record(target: File): VideoTake

    suspend fun close()
}

interface VideoTake {
    /** Returns true once recording has really begun, or false if it ended first. */
    suspend fun begun(): Boolean

    /** Asks it to end. Returns at once. May be called twice. */
    fun stop()

    /** Returns once the file is complete, and says whether there is anything in it. */
    suspend fun finished(): Boolean
}

/**
 * Records video in files of ten seconds. If the camera is lost, or says that it records while its files stay
 * empty, this fails and the engine tries again.
 */
class VideoPart(
    private val open: suspend () -> VideoCamera,
    private val keeper: SegmentKeeper,
    private val clock: Clock,
) : SosPart {
    override suspend fun run(session: SosSession, working: () -> Unit) {
        val camera = withTimeoutOrNull(OPEN_MILLIS) { open() } ?: error("the camera did not open")
        val recording = Recording(camera, session.sosId, working)
        try {
            while (true) recording.recordOne()
        } finally {
            withContext(NonCancellable) {
                // Closing the camera first would cut off the last recording.
                withTimeoutOrNull(FINISH_MILLIS) { recording.saving?.job?.join() }
                camera.close()
            }
        }
    }

    private inner class Recording(val camera: VideoCamera, val sosId: String, val working: () -> Unit) {
        /** The last file, until it is sealed. The next one is recorded meanwhile. */
        var saving: SegmentKeeper.Keeping? = null

        suspend fun recordOne() {
            val before = saving
            val draft = keeper.next(sosId, MediaTrack.AV)
            val take = try {
                camera.record(draft.file)
            } catch (e: Throwable) {
                keeper.discard(draft)
                throw e
            }
            var startedAt = clock.now()
            try {
                check(withTimeoutOrNull(BEGIN_MILLIS) { take.begun() } == true) { "the camera did not start recording" }
                startedAt = clock.now()
                val endedEarly = withTimeoutOrNull(SEGMENT_MILLIS) {
                    // Only a file with something in it shows that the camera works.
                    if (before != null) check(before.hasContent.await()) { "the camera gives no pictures" }
                    if (before != null) working()
                    take.finished()
                } != null
                check(!endedEarly) { "the camera stopped recording" }
            } finally {
                // Even a recording that was cut off is worth keeping.
                take.stop()
                saving = keeper.keep(draft, startedAt) { withTimeoutOrNull(FINISH_MILLIS) { take.finished() } == true }
            }
        }
    }

    private companion object {
        const val OPEN_MILLIS = 15_000L
        const val BEGIN_MILLIS = 8_000L
        const val SEGMENT_MILLIS = 10_000L
        const val FINISH_MILLIS = 5_000L
    }
}
