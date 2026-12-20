package io.github.pbassill.homeward.alert.recording

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * @property arrived how many segments the relay holds so far.
 * @property missing numbers that never arrived, or have not yet.
 * @property unplayable segments that arrived but could not be opened or played.
 * @property moment when what is playing was recorded, on the child's clock.
 * @property newest when the newest segment was recorded.
 * @property silenced Android does not let the sound be heard now, as during a call. The picture goes on alone.
 * @property trouble why the list could not be fetched just now, or null.
 */
data class RecordingState(
    val arrived: Int = 0,
    val missing: Int = 0,
    val unplayable: Int = 0,
    val loaded: Boolean = false,
    val started: Boolean = false,
    val paused: Boolean = false,
    val moment: Long? = null,
    val hasPicture: Boolean = false,
    val newest: Long? = null,
    val silenced: Boolean = false,
    val trouble: LinkException.Reason? = null,
)

/**
 * Plays an SOS while it is still being recorded. Sound leads, and the picture follows it by the child's clock,
 * so a lost or late segment on one track never holds up the other. [sound] and [picture] are used only
 * from [scope], which must be on the main thread.
 */
class RecordingPlayer(
    private val sosId: String,
    private val device: String,
    private val media: MediaDownload,
    private val clock: Clock,
    private val sound: Deck,
    private val picture: Deck,
    private val scope: CoroutineScope,
) {
    private val cache = SegmentCache(media, clock, scope)
    private val items = LinkedHashMap<Long, MediaItem>()
    private var timeline = Timeline(emptyList())

    /** The last segment given to [sound], or the one before where playing should begin. */
    private var fed: MediaItem? = null
    private var next: MediaItem? = null
    private var lost = 0
    private var lastSeek = 0L
    private var fromNewest = false

    /** Where the picture has got to by itself, and since when, while the sound may not be heard. */
    private var alone: Alone? = null

    private class Alone(val moment: Long, val since: Long)

    private val current = MutableStateFlow(RecordingState())
    val state = current.asStateFlow()

    /** Call once. [live] says whether more segments are to be expected soon. */
    fun start(live: () -> Boolean) {
        scope.launch {
            while (true) {
                fetchList()
                delay(if (live()) LIST_MILLIS else LIST_WHEN_OVER_MILLIS)
            }
        }
        scope.launch {
            while (true) {
                tick()
                delay(TICK_MILLIS)
            }
        }
    }

    /** From the newest segment, and then each new one as it comes. */
    fun playNewest() {
        fromNewest = true
        playFrom(timeline.newest)
    }

    fun playFromStart() {
        fromNewest = false
        playFrom(timeline.sound.firstOrNull())
    }

    fun setPaused(paused: Boolean) {
        sound.setPaused(paused)
        picture.setPaused(paused)
        current.update { it.copy(paused = paused) }
    }

    private fun playFrom(item: MediaItem?) {
        cache.forgetLost()
        lost = 0
        sound.clear()
        picture.clear()
        alone = null
        fed = null
        next = item
        setPaused(false)
        current.update { it.copy(started = true) }
        tick()
    }

    suspend fun fetchList() {
        try {
            val fresh = media.list(sosId, items.keys.maxOrNull() ?: 0).filter { it.device == device }
            fresh.forEach { items[it.index] = it }
            if (fresh.isNotEmpty()) timeline = Timeline(items.values)
            current.update {
                it.copy(arrived = items.size, missing = timeline.missing, loaded = true, newest = timeline.newest?.startedAt, trouble = null)
            }
        } catch (e: LinkException) {
            Logs.warn("the recordings could not be listed", e)
            current.update { it.copy(trouble = e.reason) }
        }
    }

    fun tick() {
        var moment: Long? = null
        if (current.value.started) {
            feedSound()
            moment = momentNow()
            if (moment != null) followPicture(moment)
        }
        current.update {
            it.copy(
                unplayable = lost + sound.skipped + picture.skipped,
                moment = moment,
                hasPicture = moment != null && picture.playing != null,
                silenced = alone != null,
            )
        }
    }

    /**
     * The moment to show. Sound leads. But the parent may be talking to the police while watching, and Android stops the
     * sound during a call, so then the picture goes on by this phone's clock.
     */
    private fun momentNow(): Long? {
        val heard = sound.playing
        val before = alone
        if (current.value.paused) {
            alone = before?.let { Alone(it.now(), clock.elapsed()) }
            return alone?.moment ?: heard?.moment()
        }
        if (!sound.silenced) {
            alone = null
            if (before == null) return heard?.moment()
            // What was said meanwhile can be heard again later. What happens now cannot wait.
            if (fromNewest) playNewest()
            return sound.playing?.moment()
        }
        if (clock.elapsed() - lastTry > TRY_MILLIS) {
            lastTry = clock.elapsed()
            sound.tryAgain()
        }
        val now = before ?: Alone(heard?.moment() ?: return null, clock.elapsed())
        // At the end of what has arrived it waits for more, and does not run ahead.
        val end = timeline.picture.lastOrNull()?.startedAt?.plus(Timeline.SEGMENT_MILLIS) ?: now.moment
        alone = if (now.now() <= end) now else Alone(end, clock.elapsed())
        return alone?.now()
    }

    private var lastTry = 0L

    private fun Alone.now() = moment + clock.elapsed() - since

    private fun Deck.Playing.moment() = item.startedAt + position

    private fun feedSound() {
        if (sound.left >= QUEUE) return
        val last = fed
        val wanted = next ?: (if (last == null) timeline.newest else timeline.soundAfter(last)) ?: return
        // Something is missing in between. It may only be late, so wait until there is nothing left to play.
        if (last != null && !timeline.follows(wanted, last) && sound.left > 0) return
        when (val content = cache.request(wanted)) {
            Content.Coming -> return
            Content.Lost -> lost++
            is Content.Ready -> sound.add(wanted, content.bytes)
        }
        fed = wanted
        next = null
    }

    private fun followPicture(moment: Long) {
        val wanted = timeline.pictureAt(moment)
        if (wanted == null) {
            if (picture.playing != null) picture.clear()
            return
        }
        val offset = moment - wanted.startedAt
        val seen = picture.playing
        // It has been shown to its end, and the next one has not come.
        if (seen == null && moment >= timeline.endOf(wanted)) return
        if (seen?.item != wanted) {
            val content = cache.request(wanted)
            if (content is Content.Ready && mayMove()) picture.playNow(wanted, content.bytes, offset)
        } else if (abs(seen.position - offset) > DRIFT_MILLIS && mayMove()) {
            picture.seek(offset)
        }
        // Have the next one ready, so that the picture does not stop at every join.
        timeline.picture.firstOrNull { it.startedAt > wanted.startedAt }?.let(cache::request)
    }

    /** A segment shorter than expected ends early. Do not restart it at every tick. */
    private fun mayMove(): Boolean {
        if (clock.elapsed() - lastSeek < SEEK_GAP_MILLIS) return false
        lastSeek = clock.elapsed()
        return true
    }

    companion object {
        const val TICK_MILLIS = 250L
        const val LIST_MILLIS = 3_000L
        private const val LIST_WHEN_OVER_MILLIS = 30_000L
        private const val QUEUE = 2
        private const val TRY_MILLIS = 2_000L
        private const val DRIFT_MILLIS = 700L
        private const val SEEK_GAP_MILLIS = 1_000L
    }
}
