package io.github.pbassill.homeward.alert.recording

import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.core.protocol.MediaTrack

/**
 * One child's recording of one SOS, put in order from whatever has arrived. Sound and picture are
 * separate tracks that fail separately, so either may have holes or be missing altogether.
 *
 * A segment says when it began but not how long it lasts. It is taken to last until the next one
 * on its track, and no longer than [SEGMENT_MILLIS].
 */
class Timeline(items: Collection<MediaItem>) {
    private val audio = items.filter { it.track == MediaTrack.AUDIO }.inOrder()
    val picture: List<MediaItem> = items.filter { it.track == MediaTrack.AV }.inOrder()

    /** What to listen to: the sound track, and the video's own sound wherever that has a hole. */
    val sound: List<MediaItem> = (audio + picture.filter(::hasNoAudio)).sortedWith(byTime)

    val newest: MediaItem? get() = sound.maxWithOrNull(byTime)

    /** Numbers that have not arrived, on either track. A recording still coming in may fill them later. */
    val missing: Int = listOf(audio, picture).sumOf { track ->
        val numbers = track.mapTo(HashSet()) { it.number }
        (numbers.maxOrNull()?.plus(1) ?: 0) - numbers.size
    }

    fun endOf(item: MediaItem): Long {
        val next = (if (item.track == MediaTrack.AUDIO) audio else picture).firstOrNull { it.startedAt > item.startedAt }
        return minOf(item.startedAt + SEGMENT_MILLIS, next?.startedAt ?: Long.MAX_VALUE)
    }

    /** What to hear after [last]. Null if it has not arrived. */
    fun soundAfter(last: MediaItem): MediaItem? =
        sound.firstOrNull { byTime.compare(it, last) > 0 }
            // The child's clock was put back. Numbers on one track always go up, so follow those.
            ?: sound.filter { it.track == last.track && it.number > last.number }.minByOrNull { it.number }

    /** Whether nothing seems to be missing between two segments. */
    fun follows(next: MediaItem, last: MediaItem): Boolean = next.startedAt - endOf(last) in -SEGMENT_MILLIS..GAP_MILLIS

    /** The video segment that was being recorded at [moment], on the child's clock. */
    fun pictureAt(moment: Long): MediaItem? =
        picture.lastOrNull { it.startedAt <= moment }?.takeIf { moment < endOf(it) + GAP_MILLIS }

    private fun hasNoAudio(video: MediaItem): Boolean {
        val end = endOf(video)
        val heard = audio.sumOf { (minOf(endOf(it), end) - maxOf(it.startedAt, video.startedAt)).coerceAtLeast(0) }
        return heard * 2 < end - video.startedAt
    }

    private fun List<MediaItem>.inOrder() = distinctBy { it.seq }.sortedWith(byTime)

    companion object {
        const val SEGMENT_MILLIS = 10_000L
        const val GAP_MILLIS = 1_500L

        /** The link adds this to a number when the relay already holds a different recording under it. */
        private const val SEALED_AGAIN = 1_000_000

        private val MediaItem.number: Int get() = seq % SEALED_AGAIN
        private val byTime = compareBy<MediaItem>({ it.startedAt }, { it.track }, { it.number }, { it.seq })
    }
}
