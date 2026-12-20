package io.github.pbassill.homeward.contract

import io.github.pbassill.homeward.core.protocol.MediaTrack
import kotlinx.coroutines.flow.StateFlow

/** @property dropped segments deleted before upload because storage ran low. */
data class UploadBacklog(val segments: Int = 0, val bytes: Long = 0, val dropped: Int = 0)

/** Child phones: gets recorded segments to the parents. */
interface MediaUpload {
    val backlog: StateFlow<UploadBacklog>

    /**
     * Seals [plain] to the parents, saves only the sealed form, and uploads it when possible. After this
     * returns true, delete the plain file. [seq] counts from 0 for each track in one SOS. Returns false if
     * there was no room to save it: the segment is lost and recording should carry on.
     */
    suspend fun submit(sosId: String, track: MediaTrack, seq: Int, startedAt: Long, plain: ByteArray): Boolean
}

/** A segment the relay holds. [index] increases in the order segments arrived. */
data class MediaItem(
    val index: Long,
    val sosId: String,
    val device: String,
    val track: MediaTrack,
    val seq: Int,
    val startedAt: Long,
    val size: Long,
)

/** Everything the relay holds from one phone for one SOS. */
data class Recording(val sosId: String, val device: String, val segments: Int, val bytes: Long, val receivedAt: Long)

/** Parent phones: reads recordings. Every call throws [LinkException] when the relay cannot be reached or refuses. */
interface MediaDownload {
    /** Every recording the relay holds, including any that no alert mentioned. */
    suspend fun recordings(): List<Recording>

    /** Segments with an index above [after], oldest first. */
    suspend fun list(sosId: String, after: Long = 0): List<MediaItem>

    /** Downloads, checks the child's signature and decrypts. The result is a whole MP4 or JPEG. */
    suspend fun open(item: MediaItem): ByteArray

    /** Deletes every recording of this SOS from the relay. It cannot be undone. */
    suspend fun deleteAll(sosId: String)

    /** Deletes every recording from one phone, which may have left the family. It cannot be undone. */
    suspend fun deleteFrom(device: String)
}

class LinkException(val reason: Reason, cause: Throwable? = null) : Exception("link: $reason", cause) {
    enum class Reason { OFFLINE, REFUSED, NOT_PAIRED, DAMAGED, LOCKED }
}
