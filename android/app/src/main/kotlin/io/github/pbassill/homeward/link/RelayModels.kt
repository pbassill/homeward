package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.SignedRoster
import kotlinx.serialization.Serializable

/** The relay's JSON bodies (PROTOCOL 8). */
@Serializable
data class ChallengeRequest(val family: String, val device: String)

@Serializable
data class ChallengeReply(val challenge: String, val expiresAt: Long)

@Serializable
data class SessionRequest(val family: String, val device: String, val challenge: String, val sig: String)

@Serializable
data class SessionReply(val token: String, val expiresAt: Long)

@Serializable
data class RosterList(val items: List<SignedRoster>, val next: Long? = null)

@Serializable
data class CreateJoin(val joinId: String)

@Serializable
data class JoinRequest(val device: String, val signPub: String, val mac: String)

@Serializable
data class JoinStatus(val state: String, val device: String? = null, val signPub: String? = null, val mac: String? = null)

/** Either a signed roster or `{"state":"waiting"}`. */
@Serializable
data class JoinRoster(val state: String? = null, val body: String? = null, val by: String? = null, val sig: String? = null) {
    fun roster(): SignedRoster? = if (body != null && by != null && sig != null) SignedRoster(body, by, sig) else null
}

@Serializable
data class Accepted(val cursor: Long, val receivedAt: Long)

@Serializable
data class ErrorReply(val error: String = "")

@Serializable
data class MediaList(val items: List<MediaEntry>, val next: Long? = null)

@Serializable
data class MediaEntry(val index: Long, val device: String, val track: String, val seq: Int, val startedAt: Long, val size: Long)

@Serializable
data class RecordingList(val items: List<RecordingEntry>, val next: Long? = null)

@Serializable
data class RecordingEntry(
    val index: Long,
    val sosId: String,
    val device: String,
    val segments: Int,
    val bytes: Long,
    val receivedAt: Long,
)

/** One line of the stream. Unknown types are skipped. */
@Serializable
data class StreamLine(
    val type: String,
    val cursor: Long = 0,
    val receivedAt: Long = 0,
    val envelope: Envelope? = null,
    val joinId: String? = null,
)

/**
 * The relay answered, but not with success.
 *
 * @property code the relay's short error code, which is safe to log.
 */
class RelayException(val status: Int, val code: String, val retryAfterMillis: Long? = null) : Exception("relay said $status")
