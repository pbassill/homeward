package io.github.pbassill.homeward.sos

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import io.github.pbassill.homeward.Logs
import kotlinx.coroutines.delay
import java.io.File
import java.nio.ByteBuffer

/** [SoundSource] on the real microphone. One thread reads it, so nothing here is locked. */
class Microphone private constructor(private val record: AudioRecord, private val codec: MediaCodec) : SoundSource {
    private val info = MediaCodec.BufferInfo()
    private var samples = 0L
    private var format: MediaFormat? = null

    override val silenced: Boolean get() = record.activeRecordingConfiguration?.isClientSilenced ?: false

    /** An encoder buffer that is waiting for sound, or -1. */
    private var input = -1

    override suspend fun read(): AacFrame? {
        val fed = feed()
        val frame = drain()
        if (!fed && frame == null) delay(PAUSE_MILLIS)
        return frame
    }

    /** Never waits for the microphone: a read that hangs could not be cancelled, and nobody would notice. */
    private fun feed(): Boolean {
        if (input < 0) input = codec.dequeueInputBuffer(0)
        if (input < 0) return false
        val buffer = checkNotNull(codec.getInputBuffer(input))
        val wanted = minOf(buffer.capacity(), FRAME_SAMPLES * BYTES_PER_SAMPLE)
        val size = record.read(buffer, wanted, AudioRecord.READ_NON_BLOCKING)
        check(size >= 0) { "the microphone stopped: $size" }
        if (size == 0) return false
        codec.queueInputBuffer(input, 0, size, samples * 1_000_000 / SAMPLE_RATE, 0)
        input = -1
        samples += size / BYTES_PER_SAMPLE
        return true
    }

    private fun drain(): AacFrame? {
        val index = codec.dequeueOutputBuffer(info, 0)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = codec.outputFormat
        if (index < 0) return null
        try {
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || info.size == 0) return null
            val buffer = checkNotNull(codec.getOutputBuffer(index))
            buffer.position(info.offset).limit(info.offset + info.size)
            return AacFrame(ByteArray(info.size).also(buffer::get), info.presentationTimeUs)
        } finally {
            codec.releaseOutputBuffer(index, false)
        }
    }

    override fun file(target: File): SoundFile = Mp4Sound(target, checkNotNull(format) { "the encoder gave no format" })

    override fun close() {
        // Each on its own: whatever is not released keeps the microphone from the next attempt.
        quietly { record.stop() }
        quietly { record.release() }
        quietly { codec.stop() }
        quietly { codec.release() }
    }

    companion object {
        private const val SAMPLE_RATE = 44_100
        private const val FRAME_SAMPLES = 1_024
        private const val BYTES_PER_SAMPLE = 2
        private const val BITS_PER_SECOND = 64_000
        private const val PAUSE_MILLIS = 10L

        /** Enough to lose nothing while the disk is busy. */
        private const val BUFFER_SECONDS = 4

        /** Throws if the microphone may not be used, or cannot be. */
        @SuppressLint("MissingPermission") // Without it this throws, and the engine reports that the sound has failed.
        fun open(): Microphone {
            val record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build(),
                )
                .setBufferSizeInBytes(SAMPLE_RATE * BYTES_PER_SAMPLE * BUFFER_SECONDS)
                .build()
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val wanted = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1)
                wanted.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                wanted.setInteger(MediaFormat.KEY_BIT_RATE, BITS_PER_SECOND)
                codec.configure(wanted, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "the microphone did not start" }
                return Microphone(record, codec)
            } catch (e: Throwable) {
                quietly { record.release() }
                codec?.let { quietly { it.release() } }
                throw e
            }
        }
    }
}

private class Mp4Sound(target: File, format: MediaFormat) : SoundFile {
    private val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val track: Int
    private val info = MediaCodec.BufferInfo()
    private var firstMicros: Long? = null

    init {
        try {
            track = muxer.addTrack(format)
            muxer.start()
        } catch (e: Throwable) {
            abandon()
            throw e
        }
    }

    override fun write(frame: AacFrame) {
        val first = firstMicros ?: frame.timeMicros.also { firstMicros = it }
        info.set(0, frame.bytes.size, frame.timeMicros - first, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(track, ByteBuffer.wrap(frame.bytes), info)
    }

    override fun finish() {
        muxer.stop()
        muxer.release()
    }

    override fun abandon() = quietly { muxer.release() }
}

private fun quietly(step: () -> Unit) = try {
    step()
} catch (e: RuntimeException) {
    Logs.warn("could not close the microphone cleanly", e)
}
