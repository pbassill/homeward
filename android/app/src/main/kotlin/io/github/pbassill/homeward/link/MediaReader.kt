package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.LinkException.Reason
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.Recording
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.protocol.KeyUnavailableException
import io.github.pbassill.homeward.core.protocol.MediaFrame
import io.github.pbassill.homeward.core.protocol.MediaSegmentInfo
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.store.FamilyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** [MediaDownload]: nothing is returned unless the child's own phone signed it. */
class MediaReader(private val family: FamilyStore, private val connection: () -> Connection) : MediaDownload {
    override suspend fun recordings(): List<Recording> = relay {
        val all = pages(0) { after -> sessions.with { api.listRecordings(it, after) }.let { Page(it.items, it.next) } }
        all.map { Recording(it.sosId, it.device, it.segments, it.bytes, it.receivedAt) }
    }

    override suspend fun list(sosId: String, after: Long): List<MediaItem> = relay {
        val all = pages(after) { from -> sessions.with { api.listMedia(it, sosId, from) }.let { Page(it.items, it.next) } }
        all.mapNotNull { entry ->
            MediaTrack.of(entry.track)?.let { track ->
                MediaItem(entry.index, sosId, entry.device, track, entry.seq, entry.startedAt, entry.size)
            }
        }
    }

    override suspend fun open(item: MediaItem): ByteArray = relay {
        val identity = family.identity.value ?: throw LinkException(Reason.NOT_PAIRED)
        val child = identity.roster.device(item.device)?.takeIf { it.role == Role.CHILD } ?: throw LinkException(Reason.DAMAGED)
        val keys = family.contentKeys() ?: throw LinkException(Reason.NOT_PAIRED)
        val frame = sessions.with { api.getMedia(it, item.sosId, item.device, item.track.wire, item.seq) }
        val info = MediaSegmentInfo(identity.family, item.device, item.sosId, item.track, item.seq, item.startedAt)
        withContext(Dispatchers.Default) { MediaFrame.open(info, frame, keys.parents, child.publicKey()) }
    }

    override suspend fun deleteAll(sosId: String) = relay { sessions.with { api.deleteMedia(it, sosId) } }

    override suspend fun deleteFrom(device: String) = relay { sessions.with { api.deleteMediaFrom(it, device) } }

    private class Page<T>(val items: List<T>, val next: Long?)

    /** Asks until a page is empty, which is the only sign that there is nothing more. */
    private suspend fun <T> pages(start: Long, fetch: suspend (after: Long) -> Page<T>): List<T> {
        val all = ArrayList<T>()
        var after = start
        while (true) {
            val page = fetch(after)
            all += page.items
            val next = page.next
            if (page.items.isEmpty() || next == null || next <= after) return all
            after = next
        }
    }

    private suspend fun <T> relay(call: suspend Connection.() -> T): T = try {
        connection().call()
    } catch (e: IOException) {
        throw LinkException(Reason.OFFLINE, e)
    } catch (e: RelayException) {
        throw LinkException(if (isWorthRetrying(e.status) && e.status != 401) Reason.OFFLINE else Reason.REFUSED, e)
    } catch (e: ProtocolException) {
        throw LinkException(Reason.DAMAGED, e)
    } catch (e: KeyUnavailableException) {
        throw LinkException(Reason.LOCKED, e)
    } catch (e: GeneralSecurityException) {
        throw LinkException(Reason.OFFLINE, e)
    } catch (e: ProviderException) {
        throw LinkException(Reason.OFFLINE, e)
    }
}
