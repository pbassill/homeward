package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.Retain
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.Roster
import io.github.pbassill.homeward.core.protocol.Rosters
import io.github.pbassill.homeward.core.protocol.SignedRoster
import io.github.pbassill.homeward.core.protocol.authString
import kotlinx.serialization.KSerializer
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockResponseBody
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okio.BufferedSink
import java.util.concurrent.LinkedBlockingQueue

/**
 * A small relay for one family that follows PROTOCOL 8 closely enough to test the phone against it. It
 * checks session signatures. The real relay has tests of its own.
 */
class FakeRelay : Dispatcher(), AutoCloseable {
    class Stored(val cursor: Long, val envelope: Envelope, val receivedAt: Long)
    private class Segment(val index: Long, val startedAt: Long)
    private class Join(val creator: String, var state: String = "waiting", var request: JoinRequest? = null)

    private val server = MockWebServer()
    private val sessions = mutableMapOf<String, String>()
    private val challenges = mutableSetOf<String>()
    private val joins = mutableMapOf<String, Join>()
    private val streams = mutableListOf<Pair<String, LinkedBlockingQueue<String>>>()

    var setupToken = "test-setup-token"
    var roster: SignedRoster? = null
        set(value) {
            field = value
            if (value != null && value !in rosters) rosters += value
        }

    /** Every roster it has accepted, in order. */
    val rosters = mutableListOf<SignedRoster>()
    val envelopes = mutableListOf<Stored>()

    /** Everything accepted from the phones, `live` envelopes included, in order. */
    val posted = mutableListOf<Envelope>()

    /** By `sosId/device/track/seq`. */
    val media = linkedMapOf<String, ByteArray>()
    private val segments = mutableMapOf<String, Segment>()

    /** The relay's own clock. */
    var now: () -> Long = { RECEIVED_AT }
    val requests = mutableListOf<String>()

    /** A phone that can send but is not given its stream, as on a bad connection. */
    @Volatile
    var tellsNothingTo: String? = null

    /** Accepts these and then delivers them to nobody, as if they had run out before the phone was back. */
    @Volatile
    var loses: (Envelope) -> Boolean = { false }

    /** Answers instead of the relay when it returns something. */
    @Volatile
    var interfere: (RecordedRequest) -> MockResponse? = { null }

    /** Answers instead of the relay after it has done its work, so that the phone cannot know whether it did. */
    @Volatile
    var afterwards: (RecordedRequest) -> MockResponse? = { null }

    val url: String get() = server.url("/").toString().trimEnd('/')

    fun start(): FakeRelay = apply {
        server.dispatcher = this
        server.start()
    }

    override fun close() {
        synchronized(this) { streams.forEach { it.second.add(END) } }
        server.close()
    }

    @Synchronized
    fun forgetSessions() = sessions.clear()

    /** Goes back to an earlier roster, as a relay that is restored from a backup does. */
    @Synchronized
    fun restoreRoster(old: SignedRoster) {
        rosters.retainAll { versionOf(it) <= versionOf(old) }
        roster = old
        sessions.clear()
    }

    @Synchronized
    fun endStreams() {
        streams.forEach { it.second.add(END) }
        streams.clear()
    }

    @Synchronized
    fun streamCount() = streams.size

    /** Stores and delivers, as if another phone had posted it. */
    @Synchronized
    fun deliver(envelope: Envelope, cursor: Long = (envelopes.maxOfOrNull { it.cursor } ?: 0) + 1): Long {
        val live = envelope.retain == Retain.LIVE
        val at = now()
        if (envelope.retain.startsWith("latest:")) {
            envelopes.removeAll { it.envelope.from == envelope.from && it.envelope.to == envelope.to && it.envelope.retain == envelope.retain }
        }
        if (!live) envelopes += Stored(cursor, envelope, at)
        streams.filter { (device, _) -> isFor(envelope, device) }
            .forEach { it.second.add(line(StreamLine("envelope", if (live) 0 else cursor, at, envelope))) }
        return cursor
    }

    @Synchronized
    fun sendLine(line: String) = streams.forEach { it.second.add(line) }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath.removePrefix("/v1/")
        synchronized(this) { requests += "${request.method} $path" }
        interfere(request)?.let { return it }
        val answer = synchronized(this) { answer(request, path.split('/')) }
        return afterwards(request) ?: answer
    }

    @Synchronized
    fun forgetJoins() = joins.clear()

    private fun answer(request: RecordedRequest, path: List<String>): MockResponse {
        val body = request.body?.utf8().orEmpty()
        val token = request.headers["Authorization"]?.removePrefix("Bearer ")
        val open = when {
            path == listOf("auth", "challenge") -> {
                val challenge = Ids.random() + Ids.random()
                challenges += challenge
                json(ChallengeReply.serializer(), ChallengeReply(challenge, now() + 60_000))
            }
            path == listOf("auth", "session") -> openSession(HomewardJson.decodeFromString(SessionRequest.serializer(), body))
            path == listOf("families") && token != setupToken -> refuse(401, "unauthorized")
            path == listOf("families") && roster != null -> refuse(409, "exists")
            path == listOf("families") -> {
                roster = HomewardJson.decodeFromString(SignedRoster.serializer(), body)
                MockResponse(code = 201)
            }
            path.getOrNull(2) == "request" -> answerJoin(path[1], HomewardJson.decodeFromString(JoinRequest.serializer(), body))
            path.getOrNull(2) == "roster" -> joinRoster(path[1])
            else -> null
        }
        if (open != null) return open
        val device = sessions[token] ?: return refuse(401, "unauthorized")
        return when {
            path == listOf("roster") && request.method == "GET" -> json(SignedRoster.serializer(), checkNotNull(roster))
            path == listOf("roster") -> putRoster(HomewardJson.decodeFromString(SignedRoster.serializer(), body))
            path == listOf("rosters") -> {
                val page = rosters.filter { versionOf(it) > request.after() }.take(ROSTERS_A_PAGE)
                json(RosterList.serializer(), RosterList(page, page.lastOrNull()?.let(::versionOf)))
            }
            path == listOf("joins") -> {
                joins[HomewardJson.decodeFromString(CreateJoin.serializer(), body).joinId] = Join(device)
                MockResponse(code = 201)
            }
            path[0] == "joins" -> {
                val join = joins.getValue(path[1])
                json(JoinStatus.serializer(), JoinStatus(join.state, join.request?.device, join.request?.signPub, join.request?.mac))
            }
            path == listOf("envelopes") -> {
                val envelope = HomewardJson.decodeFromString(Envelope.serializer(), body)
                val known = envelopes.firstOrNull { it.envelope.id == envelope.id }
                if (Ids.isValid(envelope.to) && devices().none { it.id == envelope.to }) return refuse(400, "unknown_recipient")
                if (known == null) posted += envelope
                if (loses(envelope)) return json(Accepted.serializer(), Accepted(1, now()), 202)
                json(Accepted.serializer(), Accepted(known?.cursor ?: deliver(envelope), known?.receivedAt ?: now()), 202)
            }
            path == listOf("stream") && device == tellsNothingTo -> refuse(503, "busy")
            path == listOf("stream") -> stream(device, checkNotNull(request.url.queryParameter("after")).toLong())
            path[0] == "media" && request.method == "PUT" -> putMedia(path.drop(1), device, request)
            path[0] == "media" && request.method == "DELETE" -> {
                val from = request.url.queryParameter("device")
                media.keys.removeAll { key -> key.split('/').let { if (from == null) it[0] == path[1] else it[1] == from } }
                MockResponse(code = 204)
            }
            path == listOf("media") -> json(RecordingList.serializer(), RecordingList(recordingsAfter(request.after())))
            path[0] == "media" && path.size == 2 -> json(MediaList.serializer(), MediaList(segmentsAfter(path[1], request.after())))
            path[0] == "media" && path.size == 5 -> {
                val frame = media[path.drop(1).joinToString("/")] ?: return refuse(404, "not_found")
                MockResponse.Builder().body(okio.Buffer().write(frame)).build()
            }
            else -> refuse(404, "not_found")
        }
    }

    private fun openSession(ask: SessionRequest): MockResponse {
        val signPub = devices().firstOrNull { it.id == ask.device }?.signPub
        val text = authString(ask.family, ask.device, ask.challenge).toByteArray()
        val good = challenges.remove(ask.challenge) && signPub != null &&
            Signatures.verify(P256.decodePublic(signPub), text, checkNotNull(B64u.decode(ask.sig)))
        if (!good) return refuse(401, "unauthorized")
        val token = Ids.random()
        sessions[token] = ask.device
        return json(SessionReply.serializer(), SessionReply(token, 0))
    }

    private fun answerJoin(joinId: String, request: JoinRequest): MockResponse {
        val join = joins[joinId] ?: return refuse(404, "not_found")
        if (join.request != null && join.request != request) return refuse(409, "join_used")
        join.request = request
        join.state = "requested"
        return MockResponse(code = 202)
    }

    private fun joinRoster(joinId: String): MockResponse {
        val join = joins[joinId] ?: return refuse(404, "not_found")
        val device = join.request?.device ?: return refuse(404, "not_found")
        // The new phone can check only what the parent whose code it read has signed.
        val found = rosters.lastOrNull { it.by == join.creator && parse(it).devices.any { listed -> listed.id == device } }
        val reply = found?.let { JoinRoster(body = it.body, by = it.by, sig = it.sig) } ?: JoinRoster(state = "waiting")
        return json(JoinRoster.serializer(), reply)
    }

    private fun RecordedRequest.after() = checkNotNull(url.queryParameter("after")).toLong()

    private fun segmentsAfter(sosId: String, after: Long): List<MediaEntry> = media.entries.mapNotNull { (key, frame) ->
        val (sos, device, track, seq) = key.split('/')
        val segment = segments[key]?.takeIf { sos == sosId && it.index > after }
        segment?.let { MediaEntry(it.index, device, track, seq.toInt(), it.startedAt, frame.size.toLong()) }
    }

    private fun recordingsAfter(after: Long): List<RecordingEntry> = media.keys.groupBy { it.split('/').take(2) }
        .map { (of, keys) ->
            RecordingEntry(keys.minOf { segments.getValue(it).index }, of[0], of[1], keys.size, keys.sumOf { media.getValue(it).size.toLong() }, now())
        }
        .filter { it.index > after }

    private fun putRoster(next: SignedRoster): MockResponse {
        if (next == roster) return MockResponse(code = 204)
        if (versionOf(next) <= versionOf(checkNotNull(roster))) return refuse(409, "stale_roster")
        if (devices().none { it.id == next.by && it.role == Role.PARENT }) return refuse(403, "roster_issuer")
        try {
            Rosters.verifyNext(parse(checkNotNull(roster)), next)
        } catch (_: ProtocolException) {
            return refuse(403, "roster_signature")
        }
        val before = devices().map { it.id }
        roster = next
        (before - devices().map { it.id }.toSet()).forEach(::forget)
        streams.forEach { it.second.add("""{"type":"roster"}""") }
        return MockResponse(code = 204)
    }

    /** A phone that leaves the family is cut off at once, and what it sent or was to receive goes too. */
    private fun forget(device: String) {
        sessions.values.removeAll { it == device }
        streams.filter { it.first == device }.forEach { it.second.add(END) }
        streams.removeAll { it.first == device }
        envelopes.removeAll { it.envelope.from == device || it.envelope.to == device }
    }

    private fun putMedia(path: List<String>, device: String, request: RecordedRequest): MockResponse {
        val (sosId, track, seq) = path
        val frame = checkNotNull(request.body).toByteArray()
        val key = "$sosId/$device/$track/$seq"
        val known = media.putIfAbsent(key, frame)
        if (known == null) segments[key] = Segment(segments.size + 1L, checkNotNull(request.headers["X-Homeward-Started-At"]).toLong())
        return when {
            known == null -> MockResponse(code = 201)
            known.contentEquals(frame) -> MockResponse(code = 200)
            else -> refuse(409, "segment_conflict")
        }
    }

    private fun stream(device: String, after: Long): MockResponse {
        val queue = LinkedBlockingQueue<String>()
        queue.add("""{"type":"roster"}""")
        envelopes.filter { it.cursor > after && isFor(it.envelope, device) }
            .forEach { queue.add(line(StreamLine("envelope", it.cursor, it.receivedAt, it.envelope))) }
        streams += device to queue
        val body = object : MockResponseBody {
            override val contentLength = -1L

            override fun writeTo(sink: BufferedSink) {
                sink.flush()
                while (true) {
                    val line = queue.take()
                    if (line == END) return
                    sink.writeUtf8(line).writeUtf8("\n").flush()
                }
            }
        }
        return MockResponse.Builder().addHeader("Connection", "close").body(body).onResponseEnd(SocketEffect.CloseSocket()).build()
    }

    private fun isFor(envelope: Envelope, device: String): Boolean {
        val role = devices().firstOrNull { it.id == device }?.role ?: return false
        return envelope.from != device && Address.covers(envelope.to, device, role)
    }

    private fun devices() = parse(checkNotNull(roster)).devices

    private fun versionOf(roster: SignedRoster) = parse(roster).version

    private fun parse(roster: SignedRoster) =
        HomewardJson.decodeFromString(Roster.serializer(), checkNotNull(B64u.decode(roster.body)).decodeToString())

    private fun line(line: StreamLine) = HomewardJson.encodeToString(StreamLine.serializer(), line)

    companion object {
        const val RECEIVED_AT = 1_760_000_005_000

        /** Few, so that the tests see a phone ask for the next page. */
        private const val ROSTERS_A_PAGE = 2
        private const val END = "end"

        fun <T> json(serializer: KSerializer<T>, value: T, code: Int = 200) =
            MockResponse(code = code, body = HomewardJson.encodeToString(serializer, value))

        fun refuse(status: Int, code: String) = MockResponse(code = status, body = """{"error":"$code"}""")
    }
}
