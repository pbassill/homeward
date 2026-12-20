package io.github.pbassill.homeward.alert.recording

import android.content.Context
import android.view.TextureView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.MediaItem
import androidx.media3.common.MediaItem as PlayerItem

/** Plays a queue of segments, one after another. All calls are on the main thread. */
interface Deck {
    /** @property position milliseconds into [item]. */
    data class Playing(val item: MediaItem, val position: Long)

    /** Null once the queue has run out. */
    val playing: Playing?

    /** How many segments are left, counting the one that is playing. */
    val left: Int

    fun add(item: MediaItem, bytes: ByteArray)

    /** Drops the queue and plays [item] from [position]. */
    fun playNow(item: MediaItem, bytes: ByteArray, position: Long)

    fun seek(position: Long)

    fun setPaused(paused: Boolean)

    /** Android does not let this one be heard now, as during a call, so it stands still although nobody paused it. */
    val silenced: Boolean

    /** Asks to be heard again. Android does not always say when that is possible. */
    fun tryAgain()

    fun clear()

    /** How many segments have been skipped because the phone could not play them. */
    val skipped: Int

    fun release()
}

/** @param picture plays only the video track and stays silent. Otherwise only the sound is played. */
@UnstableApi
class ExoDeck(context: Context, private val picture: Boolean, private val onShape: (Float) -> Unit = {}) : Deck, Player.Listener {
    private val player = ExoPlayer.Builder(context).build()
    private var items = listOf<MediaItem>()
    private var paused = false
    override var skipped = 0
        private set

    init {
        val off = if (picture) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_VIDEO
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(off, true).build()
        if (!picture) {
            val speech = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
            player.setAudioAttributes(speech, /* handleAudioFocus = */ true)
        }
        player.addListener(this)
        player.playWhenReady = true
    }

    override val playing: Deck.Playing?
        get() = items.getOrNull(player.currentMediaItemIndex)?.takeIf { !isOver }
            ?.let { Deck.Playing(it, player.currentPosition.coerceAtLeast(0)) }

    override val left: Int get() = if (isOver) 0 else items.size - player.currentMediaItemIndex

    private val isOver get() = items.isEmpty() || player.playbackState == Player.STATE_ENDED

    override fun add(item: MediaItem, bytes: ByteArray) {
        if (isOver) return playNow(item, bytes, 0)
        dropPlayed()
        items = items + item
        player.addMediaSource(source(item, bytes))
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    override fun playNow(item: MediaItem, bytes: ByteArray, position: Long) {
        items = listOf(item)
        player.setMediaSource(source(item, bytes), position)
        player.prepare()
    }

    override fun seek(position: Long) = player.seekTo(position)

    override fun setPaused(paused: Boolean) {
        this.paused = paused
        player.playWhenReady = !paused
    }

    /** The player either says that it is held back, or turns its own wish to play off. */
    override val silenced: Boolean
        get() = !isOver && !paused &&
            (!player.playWhenReady || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE)

    override fun tryAgain() {
        if (!paused) player.playWhenReady = true
    }

    override fun clear() {
        items = emptyList()
        player.clearMediaItems()
    }

    override fun release() = player.release()

    fun attach(view: TextureView) = player.setVideoTextureView(view)

    fun detach(view: TextureView) = player.clearVideoTextureView(view)

    override fun onPlayerError(error: PlaybackException) {
        Logs.warn("a segment could not be played", error)
        skipped++
        val bad = player.currentMediaItemIndex
        items = items.drop(bad + 1)
        player.removeMediaItems(0, bad + 1)
        if (items.isNotEmpty()) player.prepare()
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) {
            onShape(videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height)
        }
    }

    /** Frees the memory of segments that have been heard. */
    private fun dropPlayed() {
        val done = player.currentMediaItemIndex
        if (done == 0) return
        items = items.drop(done)
        player.removeMediaItems(0, done)
    }

    private fun source(item: MediaItem, bytes: ByteArray): MediaSource {
        val data = DataSource.Factory { ByteArrayDataSource(bytes) }
        return ProgressiveMediaSource.Factory(data).createMediaSource(PlayerItem.fromUri("segment:${item.track.wire}/${item.seq}"))
    }
}
