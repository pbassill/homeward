package io.github.pbassill.homeward.alert

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import io.github.pbassill.homeward.Logs
import kotlin.math.PI
import kotlin.math.sin

/** Something loud. Calls come from one thread at a time. */
interface Siren {
    /** Starts, or checks that it is still going. Returns false if nothing can be heard. */
    fun start(): Boolean

    fun stop()
}

/**
 * A two-tone siren on the alarm stream, at full volume, made here so that it needs no file. If that
 * cannot play, the phone's own alarm sound is tried. Vibration runs either way.
 */
class AlarmSiren(context: Context) : Siren {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val vibrator = app.getSystemService(VibratorManager::class.java).defaultVibrator
    private var tone: AudioTrack? = null
    private var ringtone: Ringtone? = null
    private var volumeBefore: Int? = null
    private var vibrating = false

    override fun start(): Boolean {
        raiseVolume()
        vibrate()
        if (tone?.playState == AudioTrack.PLAYSTATE_PLAYING || ringtone?.isPlaying == true) return true
        release()
        return playTone() || playRingtone()
    }

    override fun stop() {
        release()
        if (vibrating) quietly("stop the vibration") { vibrator.cancel() }
        vibrating = false
        volumeBefore?.let { before -> quietly("restore the volume") { audio.setStreamVolume(STREAM, before, 0) } }
        volumeBefore = null
    }

    /** Once when it starts, and again if somebody has turned it right down without saying they have seen it. */
    private fun raiseVolume() = quietly("raise the volume") {
        val now = audio.getStreamVolume(STREAM)
        if (volumeBefore != null && now > audio.getStreamMinVolume(STREAM)) return@quietly
        if (volumeBefore == null) volumeBefore = now
        audio.setStreamVolume(STREAM, audio.getStreamMaxVolume(STREAM), 0)
    }

    private fun vibrate() {
        if (vibrating) return
        vibrating = quietly("vibrate") {
            val effect = VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 0)
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        }
    }

    private fun playTone(): Boolean = quietly("play the siren") {
        val samples = SirenTone.samples()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SirenTone.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
            .build()
        tone = track
        check(track.write(samples, 0, samples.size) == samples.size) { "the tone was not written" }
        check(track.setLoopPoints(0, samples.size, -1) == AudioTrack.SUCCESS) { "the tone will not repeat" }
        track.play()
        check(track.playState == AudioTrack.PLAYSTATE_PLAYING) { "the tone did not start" }
    }

    private fun playRingtone(): Boolean = quietly("play the alarm sound") {
        release()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val sound = checkNotNull(RingtoneManager.getRingtone(app, uri)) { "there is no alarm sound" }
        ringtone = sound
        sound.audioAttributes = attributes
        sound.isLooping = true
        sound.play()
    }

    private fun release() {
        tone?.let { quietly("release the siren") { it.release() } }
        ringtone?.let { quietly("stop the alarm sound") { it.stop() } }
        tone = null
        ringtone = null
    }

    /** Each part is tried on its own: a phone that will not vibrate must still make a noise. */
    private fun quietly(what: String, act: () -> Unit): Boolean = try {
        act()
        true
    } catch (e: RuntimeException) {
        Logs.warn("could not $what", e)
        false
    }

    private companion object {
        const val STREAM = AudioManager.STREAM_ALARM
        val attributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
}

/** One second of siren that joins up with itself: each half holds a whole number of waves. */
internal object SirenTone {
    const val RATE = 22_050
    private const val LOW_HZ = 780
    private const val HIGH_HZ = 1_040

    fun samples(): ShortArray = ShortArray(RATE) { i ->
        val hz = if (i < RATE / 2) LOW_HZ else HIGH_HZ
        (sin(2 * PI * hz * i / RATE) * Short.MAX_VALUE * 0.95).toInt().toShort()
    }
}
