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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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

    fun nudge() = nudges.nudge()

    override suspend fun submit(sosId: String, track: MediaTrack, seq: Int, startedAt: Long, plain: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val identity = family.identity.value ?: return@withContext false
            val saved = orFalse("a segment could not be sealed") {
                save(MediaSegmentInfo(identity.family, identity.device, sosId, track, seq, startedAt), plain)
            }
            state.value = files.backlog()
            problems.set(StatusProblem.STORAGE_LOW, !saved || files.dropped > 0)
            if (saved) added.update { it + 1 }
            saved
        }

    /** Runs until cancelled. */
    suspend fun run(): Unit = coroutineScope {
        launch { keepRunning("uploading sound and photos") { work { it.track != MediaTrack.AV } } }
        launch { keepRunning("uploading video") { work { it.track == MediaTrack.AV } } }
    }

    private fun save(info: MediaSegmentInfo, plain: ByteArray): Boolean {
        val parentsPub = family.contentKeys()?.parents?.public ?: return false
        val kept = MediaFrame.sealKeepingKey(info, plain, parentsPub, signer)
        return files.save(info, kept.frame, vault.wrap(kept.contentKey))
    }

    private suspend fun work(mine: (MediaSegmentInfo) -> Boolean): Nothing {
        val backoff = Backoff()
        while (true) {
            val nudge = nudges.count
            val additions = added.value
            val segment = files.oldestFirst().firstOrNull { mine(it.info) && (putOff[it.name] ?: 0) <= clock.elapsed() }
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

    /** Returns false if the same segment should be tried again soon. */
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
            return false
        } catch (_: GeneralSecurityException) {
            return false
        } catch (_: ProviderException) {
            return false
        } catch (_: LinkException) {
            return false
        } catch (e: RelayException) {
            if (isWorthRetrying(e.status)) return false
            Logs.warn("the relay refused a segment: ${e.status} ${e.code}")
            val renumbered = e.status == 409 && orFalse("a segment could not be renumbered") { renumber(segment, frame) }
            if (!renumbered) putOff[segment.name] = clock.elapsed() + PUT_OFF_MILLIS
            return true
        }
        files.delete(segment)
        return true
    }

    /** The relay already has a different segment under this number, so seal this one again under a higher one. */
    private fun renumber(segment: SegmentFiles.Segment, frame: ByteArray): Boolean {
        val info = segment.info
        val key = files.readKey(segment)?.let(vault::unwrap) ?: return false
        if (info.seq > Int.MAX_VALUE - RENUMBER_STEP) return false
        val saved = save(info.copy(seq = info.seq + RENUMBER_STEP), MediaFrame.reopen(info, frame, key))
        if (saved) files.delete(segment)
        return saved
    }

    private fun orFalse(failure: String, block: () -> Boolean): Boolean = try {
        block()
    } catch (e: ProtocolException) {
        Logs.warn(failure, e)
        false
    } catch (e: GeneralSecurityException) {
        Logs.warn(failure, e)
        false
    } catch (e: ProviderException) {
        Logs.warn(failure, e)
        false
    }

    private companion object {
        const val RECHECK_MILLIS = 60_000L
        const val PUT_OFF_MILLIS = 10 * 60_000L

        /** Far above any number an SOS reaches by counting, so it cannot collide with segments still to come. */
        const val RENUMBER_STEP = 1_000_000
    }
}
