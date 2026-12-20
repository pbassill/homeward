package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.MediaFrame
import io.github.pbassill.homeward.core.protocol.SignedRoster
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The relay's HTTP API. Every call throws [IOException] if the relay was not reached or made no sense,
 * and [RelayException] if it refused.
 */
class RelayApi(baseUrl: String, private val clients: RelayClients = RelayClients()) {
    private val base: HttpUrl = "$baseUrl/".toHttpUrl()

    suspend fun challenge(request: ChallengeRequest): ChallengeReply =
        logIn("v1/auth/challenge", ChallengeRequest.serializer(), request, ChallengeReply.serializer())

    suspend fun session(request: SessionRequest): SessionReply =
        logIn("v1/auth/session", SessionRequest.serializer(), request, SessionReply.serializer())

    suspend fun createFamily(setupToken: String, roster: SignedRoster) =
        send(request("v1/families", setupToken).post(json(SignedRoster.serializer(), roster)))

    suspend fun roster(token: String): SignedRoster = get("v1/roster", token, SignedRoster.serializer())

    /** Every roster after that version, oldest first. Only an empty list means that there are no more. */
    suspend fun rosters(token: String, after: Long): RosterList {
        val url = url("v1/rosters").newBuilder().addQueryParameter("after", after.toString()).build()
        return read(Request.Builder().url(url).header("Authorization", "Bearer $token"), RosterList.serializer())
    }

    suspend fun putRoster(token: String, roster: SignedRoster) =
        send(request("v1/roster", token).put(json(SignedRoster.serializer(), roster)))

    suspend fun createJoin(token: String, joinId: String) =
        send(request("v1/joins", token).post(json(CreateJoin.serializer(), CreateJoin(joinId))))

    suspend fun requestJoin(joinId: String, request: JoinRequest) =
        send(request("v1/joins/$joinId/request", null).post(json(JoinRequest.serializer(), request)))

    suspend fun joinStatus(token: String, joinId: String): JoinStatus =
        get("v1/joins/$joinId", token, JoinStatus.serializer())

    suspend fun joinRoster(joinId: String): SignedRoster? =
        get("v1/joins/$joinId/roster", null, JoinRoster.serializer()).roster()

    /** Only 202 means that the relay has the envelope. */
    suspend fun post(token: String, envelope: Envelope): Accepted {
        val request = request("v1/envelopes", token).post(json(Envelope.serializer(), envelope))
        return read(request, Accepted.serializer(), setOf(202))
    }

    /** Opens the stream and calls [onLine] for each line until the relay closes it. Cancelling closes it too. */
    suspend fun stream(token: String, after: Long, onOpen: () -> Unit, onLine: suspend (StreamLine) -> Unit) {
        val url = url("v1/stream").newBuilder().addQueryParameter("after", after.toString()).build()
        val call = clients.stream.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token").build())
        call.await().use { response ->
            refuseUnlessSuccessful(response)
            onOpen()
            val source = response.body.source()
            while (true) {
                val line = call.cancelling { source.readLineOrNull() } ?: return
                if (line.isNotBlank()) onLine(decode(StreamLine.serializer(), line))
            }
        }
    }

    suspend fun putMedia(token: String, sosId: String, track: String, seq: Int, startedAt: Long, frame: ByteArray) {
        val request = request("v1/media/$sosId/$track/$seq", token)
            .header("X-Homeward-Started-At", startedAt.toString())
            .put(frame.toRequestBody(BYTES))
        clients.media.newCall(request.build()).await().use { refuseUnless(it, setOf(200, 201)) }
    }

    suspend fun listMedia(token: String, sosId: String, after: Long): MediaList {
        val url = url("v1/media/$sosId").newBuilder().addQueryParameter("after", after.toString()).build()
        return read(Request.Builder().url(url).header("Authorization", "Bearer $token"), MediaList.serializer())
    }

    suspend fun getMedia(token: String, sosId: String, device: String, track: String, seq: Int): ByteArray {
        val call = clients.media.newCall(request("v1/media/$sosId/$device/$track/$seq", token).get().build())
        return call.await().use { response ->
            refuseUnlessSuccessful(response)
            call.cancelling { response.body.source().readAtMost(MediaFrame.MAX_BYTES.toLong()) }
        }
    }

    suspend fun listRecordings(token: String, after: Long): RecordingList {
        val url = url("v1/media").newBuilder().addQueryParameter("after", after.toString()).build()
        return read(Request.Builder().url(url).header("Authorization", "Bearer $token"), RecordingList.serializer())
    }

    suspend fun deleteMediaFrom(token: String, device: String) {
        val url = url("v1/media").newBuilder().addQueryParameter("device", device).build()
        send(Request.Builder().url(url).header("Authorization", "Bearer $token").delete())
    }

    suspend fun deleteMedia(token: String, sosId: String) = send(request("v1/media/$sosId", token).delete())

    /** Drops every connection and call, which may be tied to a network that has gone. */
    fun forgetConnections() = clients.forgetConnections()

    private fun url(path: String): HttpUrl = checkNotNull(base.resolve(path)) { "bad path" }

    private fun request(path: String, token: String?): Request.Builder =
        Request.Builder().url(url(path)).apply { if (token != null) header("Authorization", "Bearer $token") }

    private fun <T> json(serializer: KSerializer<T>, value: T): RequestBody =
        HomewardJson.encodeToString(serializer, value).toRequestBody(JSON)

    private suspend fun <T> get(path: String, token: String?, reply: KSerializer<T>): T = read(request(path, token).get(), reply)

    private suspend fun <A, B> logIn(path: String, ask: KSerializer<A>, value: A, reply: KSerializer<B>): B =
        read(request(path, null).post(json(ask, value)), reply, client = clients.logIn)

    private suspend fun send(request: Request.Builder) {
        clients.ordinary.newCall(request.build()).await().use { refuseUnlessSuccessful(it) }
    }

    private suspend fun <T> read(
        request: Request.Builder,
        reply: KSerializer<T>,
        accepted: Set<Int>? = null,
        client: OkHttpClient = clients.ordinary,
    ): T {
        val call = client.newCall(request.build())
        return call.await().use { response ->
            if (accepted == null) refuseUnlessSuccessful(response) else refuseUnless(response, accepted)
            decode(reply, call.cancelling { response.body.source().readAtMost(MAX_JSON_BYTES) }.decodeToString())
        }
    }

    private fun <T> decode(serializer: KSerializer<T>, text: String): T = try {
        HomewardJson.decodeFromString(serializer, text)
    } catch (_: IllegalArgumentException) {
        throw IOException("the relay sent something that is not in the protocol")
    }

    /** Redirects count as refusals: a sign-in page on public Wi-Fi must not look like the relay. */
    private fun refuseUnlessSuccessful(response: Response) {
        if (!response.isSuccessful) refuse(response)
    }

    /** For what may be deleted once the relay has it: any other answer, even a success, is not a receipt. */
    private fun refuseUnless(response: Response, accepted: Set<Int>) {
        if (response.code !in accepted) refuse(response)
    }

    private fun refuse(response: Response): Nothing {
        val code = try {
            HomewardJson.decodeFromString(ErrorReply.serializer(), response.peekBody(1024).string()).error
        } catch (_: IllegalArgumentException) {
            ""
        }
        val retryAfter = response.header("Retry-After")?.toLongOrNull()?.times(1000)
        throw RelayException(response.code, code.takeIf(safeCode::matches).orEmpty(), retryAfter)
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        val BYTES = "application/octet-stream".toMediaType()
        val safeCode = Regex("[a-z0-9_.-]{1,64}")
        const val MAX_JSON_BYTES = 4L * 1024 * 1024
    }
}

private const val MAX_LINE_BYTES = 256L * 1024

private fun BufferedSource.readAtMost(limit: Long): ByteArray {
    if (request(limit + 1)) throw IOException("the relay sent too much")
    return readByteArray()
}

private fun BufferedSource.readLineOrNull(): String? = if (exhausted()) null else readUtf8LineStrict(MAX_LINE_BYTES)

/** Blocking reads, run off the main thread and stopped by closing the connection. */
private suspend fun <T> Call.cancelling(read: () -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    Dispatchers.IO.dispatch(continuation.context) {
        try {
            continuation.resume(read())
        } catch (e: IOException) {
            continuation.resumeWithException(e)
        } catch (e: IllegalStateException) {
            continuation.resumeWithException(IOException("the connection was closed", e))
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) = continuation.resume(response) { _, unused, _ -> unused.close() }
    })
}

/**
 * HTTP/1.1 only, so that the stream and each upload have connections of their own. With HTTP/2 they
 * would share one, and an SOS would wait behind whatever had stalled it.
 */
class RelayClients {
    /** Wide enough that the stream and slow uploads can never keep an SOS waiting for its turn. */
    private val calls = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 32
    }

    val ordinary: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(calls)
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /** The relay pings at least every 50 seconds, so a longer silence means the connection is dead. */
    val stream: OkHttpClient = ordinary.newBuilder()
        .readTimeout(75, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    /** No limit on the whole: an upload that is cut off starts again from its first byte, for ever (PROTOCOL 8.4). */
    val media: OkHttpClient = ordinary.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    /** For logging in. An SOS may be waiting, so a relay that does not answer is asked again soon. */
    val logIn: OkHttpClient = ordinary.newBuilder()
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Also stops calls under way, which would otherwise wait on the old network until they time out. */
    fun forgetConnections() {
        calls.cancelAll()
        ordinary.connectionPool.evictAll()
    }
}
