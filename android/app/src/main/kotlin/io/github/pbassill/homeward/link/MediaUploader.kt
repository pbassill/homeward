package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.MediaUpload
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.protocol.MediaFrame
import io.github.pbassill.homeward.core.protocol.MediaSegmentInfo
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.KeyVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap

/**
 * Saves sealed segments and uploads them. Video has a worker of its own, so that its large files never
 * keep sound or photos waiting.
 */
class MediaUploader(
    private val family: FamilyStore,
    private val files: SegmentFiles,
    private val signer: Signer,
    private val vault: KeyVault,
    private val problems: Problems,
    private val clock: Clock,
    private val connection: () -> Connection,
) : MediaUpload {
    private val state = MutableStateFlow(files.backlog())
    override val backlog = state.asStateFlow()
    private val added = MutableStateFlow(0)
    private val nudges = Nudges()

    /** Segments the relay would not take, by file name, with when to ask it again. */
    private val putOff = ConcurrentHashMap<String, Long>()

    /** Videos that broke off on the way, with how often, and when to try them before any other again. */
    private val slow = ConcurrentHashMap<String, Slow>()

    private class Slow(val failures: Int, val until: Long)

    /** The relay has no room for video until then, as far as we know. */
    @Volatile
    private var videoOffUntil = 0L

    /** Which of the two workers the relay has no room for. */
    private val full = MutableStateFlow(emptySet<Boolean>())

    fun nudge() = nudges.nudge()

    override suspend fun submit(sosId: String, track: MediaTrack, seq: Int, startedAt: Long, plain: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val identity = family.identity.value ?: return@withContext false
            val info = MediaSegmentInfo(identity.family, identity.device, sosId, track, seq, startedAt)
            val saved = seal(info, plain)?.let { save(info, it) }
            state.value = files.backlog()
            if (saved != null) problems.set(StatusProblem.STORAGE_LOW, !saved || files.dropped > 0)
            if (saved == true) added.update { it + 1 }
            saved == true
        }

    /** The Keystore sometimes fails for a moment. The recording exists only in memory now, so this does not give up soon. */
    private suspend fun seal(info: MediaSegmentInfo, plain: ByteArray): MediaFrame.Kept? {
        for (wait in SEAL_WAITS) {
            delay(wait)
            orNull("a segment could not be sealed") { sealOnce(info, plain) }?.let { return it }
            if (family.identity.value == null) return null
        }
        problems.set(StatusProblem.KEYS_UNAVAILABLE, true)
        return null
    }

    /** Runs until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        launch { keepRunning("uploading sound and photos") { work { it.track != MediaTrack.AV } } }
        launch { keepRunning("uploading video") { work { it.track == MediaTrack.AV } } }
    }

    private fun sealOnce(info: MediaSegmentInfo, plain: ByteArray): MediaFrame.Kept? {
        val parentsPub = family.contentKeys()?.parents?.public ?: return null
        return MediaFrame.sealKeepingKey(info, plain, parentsPub, signer)
    }

    private fun save(info: MediaSegmentInfo, sealed: MediaFrame.Kept): Boolean =
        files.save(info, sealed.frame, orNull("the key of a segment could not be put away") { vault.wrap(sealed.contentKey) })

    private suspend fun work(mine: (MediaSegmentInfo) -> Boolean): Nothing {
        val backoff = Backoff()
        while (true) {
            val nudge = nudges.count
            val additions = added.value
            val segment = choose(files.oldestFirst().filter { mine(it.info) })
            if (segment == null) {
                // Something put off becomes due by itself, so look again now and then.
                nudges.waitFor(RECHECK_MILLIS, nudge) { added.first { it != additions } }
                continue
            }
            val settled = withContext(Dispatchers.IO) { upload(segment) }
            state.value = files.backlog()
            if (settled) backoff.reset() else nudges.waitFor(backoff.next(urgent = true), since = nudge)
        }
    }

    /**
     * The oldest, as a rule. But on a weak connection one large video that keeps breaking off must not hold up
     * the rest: after two failures it stands back for a while, and the newest has its turn.
     */
    private fun choose(waiting: List<SegmentFiles.Segment>): SegmentFiles.Segment? {
        val now = clock.elapsed()
        val ready = waiting.filter { (putOff[it.name] ?: 0) <= now && (it.info.track != MediaTrack.AV || videoOffUntil <= now) }
        val (standingBack, inTurn) = ready.partition { segment -> slow[segment.name]?.let { it.failures >= SLOW_AFTER && it.until > now } == true }
        return when {
            inTurn.isEmpty() -> standingBack.minByOrNull { slow[it.name]?.failures ?: 0 }
            standingBack.isEmpty() -> inTurn.first()
            else -> inTurn.last()
        }
    }

    private fun brokeOff(segment: SegmentFiles.Segment) {
        if (segment.info.track != MediaTrack.AV) return
        slow[segment.name] = Slow((slow[segment.name]?.failures ?: 0) + 1, clock.elapsed() + STAND_BACK_MILLIS)
    }

    private fun setFull(segment: SegmentFiles.Segment, isFull: Boolean) {
        val video = segment.info.track == MediaTrack.AV
        val now = full.updateAndGet { if (isFull) it + video else it - video }
        problems.set(StatusProblem.RELAY_STORAGE_FULL, now.isNotEmpty())
    }

    /** Returns false if it is worth a wait before the next one, which may be the same. */
    private suspend fun upload(segment: SegmentFiles.Segment): Boolean {
        val frame = files.read(segment)
        if (frame == null) {
            // It may have been deleted to make room. If it is still there, it is of no use to anyone.
            if (files.exists(segment)) files.delete(segment)
            return true
        }
        try {
            val info = segment.info
            with(connection()) {
                sessions.with { api.putMedia(it, info.sosId, info.track.wire, info.seq, info.startedAt, frame) }
            }
        } catch (_: IOException) {
            brokeOff(segment)
            return false
        } catch (_: GeneralSecurityException) {
            return false
        } catch (_: ProviderException) {
            return false
        } catch (_: LinkException) {
            return false
        } catch (e: RelayException) {
            if (e.status == STORAGE_FULL) {
                setFull(segment, true)
                // The relay keeps the last of its room for sound, and frees more only as old recordings run out.
                if (segment.info.track == MediaTrack.AV) videoOffUntil = clock.elapsed() + VIDEO_OFF_MILLIS
                return segment.info.track == MediaTrack.AV
            }
            if (isWorthRetrying(e.status)) return false
            Logs.warn("the relay refused a segment: ${e.status} ${e.code}")
            val renumbered = e.status == 409 && orNull("a segment could not be renumbered") { renumber(segment, frame) } == true
            if (!renumbered) putOff[segment.name] = clock.elapsed() + PUT_OFF_MILLIS
            return true
        }
        files.delete(segment)
        slow.remove(segment.name)
        setFull(segment, false)
        return true
    }

    /** The relay already has a different segment under this number, so seal this one again under a higher one. */
    private fun renumber(segment: SegmentFiles.Segment, frame: ByteArray): Boolean {
        val info = segment.info
        val key = files.readKey(segment)?.let(vault::unwrap) ?: return false
        if (info.seq > Int.MAX_VALUE - RENUMBER_STEP) return false
        val next = info.copy(seq = info.seq + RENUMBER_STEP)
        val saved = save(next, sealOnce(next, MediaFrame.reopen(info, frame, key)) ?: return false)
        if (saved) files.delete(segment)
        return saved
    }

    private fun <T> orNull(failure: String, block: () -> T?): T? = try {
        block()
    } catch (e: ProtocolException) {
        Logs.warn(failure, e)
        null
    } catch (e: GeneralSecurityException) {
        Logs.warn(failure, e)
        null
    } catch (e: ProviderException) {
        Logs.warn(failure, e)
        null
    }

    private companion object {
        const val RECHECK_MILLIS = 60_000L
        const val PUT_OFF_MILLIS = 10 * 60_000L
        const val STORAGE_FULL = 507
        const val VIDEO_OFF_MILLIS = 5 * 60_000L
        const val SLOW_AFTER = 2
        const val STAND_BACK_MILLIS = 2 * 60_000L

        /** Before each try. About eight seconds in all. */
        val SEAL_WAITS = longArrayOf(0, 200, 800, 2_000, 5_000)

        /** Far above any number an SOS reaches by counting, so it cannot collide with segments still to come. */
        const val RENUMBER_STEP = 1_000_000
    }
}
