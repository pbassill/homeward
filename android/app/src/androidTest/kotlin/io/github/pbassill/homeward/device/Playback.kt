package io.github.pbassill.homeward.device

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/**
 * What came out of one track when every bit of it was decoded.
 *
 * @property outputs pictures, or blocks of sound.
 */
internal class Decoded(val mime: String, val outputs: Int, val lastMicros: Long)

/** Plays a whole recording with Android's own decoders, as fast as they go, and without showing it. */
internal object Playback {
    private const val WAIT_MICROS = 10_000L
    private const val PATIENCE_NANOS = 60_000_000_000L

    /** Throws if any track cannot be decoded to its end. */
    fun decode(recording: ByteArray): List<Decoded> {
        val file = File.createTempFile("recording", ".mp4", app.cacheDir)
        try {
            file.writeBytes(recording)
            val extractor = MediaExtractor()
            val tracks = try {
                extractor.setDataSource(file.path)
                extractor.trackCount
            } finally {
                extractor.release()
            }
            return (0 until tracks).map { decodeTrack(file, it) }
        } finally {
            file.delete()
        }
    }

    private fun decodeTrack(file: File, track: Int): Decoded {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return run(codec, extractor, mime)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun run(codec: MediaCodec, extractor: MediaExtractor, mime: String): Decoded {
        val info = MediaCodec.BufferInfo()
        val deadline = System.nanoTime() + PATIENCE_NANOS
        var fedAll = false
        var outputs = 0
        var last = 0L
        while (true) {
            check(System.nanoTime() < deadline) { "the decoder for $mime hangs" }
            if (!fedAll) fedAll = feed(codec, extractor)
            val index = codec.dequeueOutputBuffer(info, WAIT_MICROS)
            if (index < 0) continue
            if (info.size > 0) {
                outputs++
                last = maxOf(last, info.presentationTimeUs)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return Decoded(mime, outputs, last)
        }
    }

    /** Returns true once there is nothing more to give it. */
    private fun feed(codec: MediaCodec, extractor: MediaExtractor): Boolean {
        val index = codec.dequeueInputBuffer(WAIT_MICROS)
        if (index < 0) return false
        val size = extractor.readSampleData(checkNotNull(codec.getInputBuffer(index)), 0)
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            return true
        }
        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
        extractor.advance()
        return false
    }
}
