package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.ValueStore
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.Identity
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** The relay and this phone's sessions with it, for one family. */
class Connection(val api: RelayApi, val sessions: Sessions, val sosSessions: Sessions = sessions)

/**
 * Holds the stream, feeds the [dispatcher] and empties the outbox. It knows nothing about Android:
 * `LinkService` keeps the process alive, and wakes this up when the network or an alarm says so.
 */
class LinkEngine(
    private val family: FamilyStore,
    private val dispatcher: Dispatcher,
    private val outbox: Outbox,
    private val cursor: ValueStore<Long>,
    private val signer: Signer,
    private val clock: Clock,
    private val newApi: (relayUrl: String) -> RelayApi,
    private val newBackoff: () -> Backoff = { Backoff() },
    /** How far this phone's clock is ahead of the relay's, at each log-in. */
    private val onClockSkew: (millis: Long) -> Unit = {},
    /** Whether the list of phones is out of date and cannot be mended from here. */
    onRosterStuck: (Boolean) -> Unit = {},
) {
    private val rosterSync = RosterSync(family, signer, clock, onRosterStuck)
    private val nudges = Nudges()
    private val restarts = MutableStateFlow(0)
    private val linkState =
        MutableStateFlow(if (family.identity.value == null) LinkState.NotPaired else LinkState.Connecting)
    private val heardAt = MutableStateFlow<Long?>(null)
    private val ahead = MutableStateFlow(0L)

    /** Counts how often the stream had to be read again from the start. */
    private val replays = AtomicInteger()

    val state = linkState.asStateFlow()
    val lastHeardAt = heardAt.asStateFlow()
    val clockAhead = ahead.asStateFlow()

    @Volatile
    private var heardElapsed = 0L

    @Volatile
    var urgent = false
        set(value) {
            val began = value && !field
            field = value
            if (began) nudges.nudge()
        }

    /** Called for every line from the relay, pings included. Keeps the phone awake and resets the watchdog. */
    @Volatile
    var onHeard: () -> Unit = {}

    private var connected: Pair<Identity, Connection>? = null

    /** Throws [LinkException] if this phone is not paired. */
    fun connection(): Connection =
        connectionFor(family.identity.value ?: throw LinkException(LinkException.Reason.NOT_PAIRED))

    /** The same connection for as long as the family, the phone and the relay are the same. */
    private fun connectionFor(identity: Identity): Connection = synchronized(this) {
        connected?.takeIf { it.first.sameLink(identity) }?.second ?: connect(identity).also { connected = identity to it }
    }

    private fun Identity.sameLink(other: Identity?) =
        family == other?.family && device == other.device && relayUrl == other.relayUrl

    /** Runs until cancelled. */
    suspend fun run() {
        family.identity.distinctUntilChanged { old, new -> old?.sameLink(new) ?: (new == null) }.collectLatest { identity ->
            if (identity == null) {
                linkState.value = LinkState.NotPaired
                return@collectLatest
            }
            linkState.value = LinkState.Connecting
            val connection = connectionFor(identity)
            coroutineScope {
                Lane.entries.forEach { lane -> launch { keepRunning("sending") { sender(lane, connection).run() } } }
                launch { keepRunning("the stream") { holdStream(connection) } }
            }
        }
    }

    /** Try everything now, without dropping a stream that works. */
    fun nudge() = nudges.nudge()

    /** The network has changed: whatever is open belongs to the old one. */
    fun reconnect() {
        synchronized(this) { connected }?.second?.api?.forgetConnections()
        restarts.update { it + 1 }
        nudges.nudge()
    }

    /** For the watchdog. Reconnects if the relay has been silent for longer than its pings allow. */
    fun checkAlive() {
        val alive = linkState.value == LinkState.Connected && clock.elapsed() - heardElapsed < SILENCE_MILLIS
        if (!alive) reconnect()
    }

    suspend fun refreshRoster() {
        syncRoster(connection())
    }

    /** Returns true if everything has to be read again. The stream that is open is then about to be closed. */
    private suspend fun syncRoster(connection: Connection): Boolean {
        val again = signingAsIo { rosterSync.refresh(connection.api, connection.sessions) }
        if (again) {
            replays.incrementAndGet()
            cursor.update { 0 }
            restarts.update { it + 1 }
        }
        return again
    }

    private fun connect(identity: Identity): Connection {
        val api = newApi(identity.relayUrl)
        val skew = { millis: Long ->
            ahead.value = millis
            onClockSkew(millis)
        }
        fun sessions() = Sessions(api, identity.family, identity.device, signer, clock, skew)
        return Connection(api, sessions(), sessions())
    }

    private fun sender(lane: Lane, connection: Connection): OutboxSender {
        // An SOS has a session of its own, so that it never waits while something else is logging in.
        val sessions = if (lane == Lane.SOS) connection.sosSessions else connection.sessions
        return OutboxSender(outbox, lane, nudges, newBackoff(), { urgent }, ::hasLeft) { envelope ->
            signingAsIo { sessions.with { connection.api.post(it, envelope) } }
        }
    }

    private fun hasLeft(deviceId: String): Boolean = family.identity.value?.roster?.let { it.device(deviceId) == null } ?: false

    private suspend fun holdStream(connection: Connection): Nothing {
        val backoff = newBackoff()
        while (true) {
            val nudge = nudges.count
            val startedAt = clock.elapsed()
            val reason = streamOnce(connection)
            if (clock.elapsed() - startedAt > SETTLED_MILLIS) backoff.reset()
            linkState.value = if (reason == null) LinkState.Connecting else LinkState.Waiting(reason)
            nudges.waitFor(backoff.next(urgent), since = nudge)
        }
    }

    /** Returns why the stream ended, or null if we ended it ourselves in order to reconnect. */
    private suspend fun streamOnce(connection: Connection): LinkState.Reason? = coroutineScope {
        val restart = restarts.value
        var reason: LinkState.Reason? = null
        val stream = launch { reason = readStream(connection) }
        val watcher = launch {
            restarts.first { it != restart }
            stream.cancel()
        }
        stream.join()
        watcher.cancel()
        reason
    }

    private suspend fun readStream(connection: Connection): LinkState.Reason = try {
        signingAsIo {
            connection.sessions.with { token ->
                // Before any SOS can arrive: one from before this phone joined makes no noise.
                family.settleJoining(ahead.value)
                connection.api.stream(token, cursor.value.value, onOpen = ::opened) { line ->
                    heard()
                    handle(line, connection)
                }
            }
        }
        LinkState.Reason.RELAY_ERROR
    } catch (e: IOException) {
        Logs.warn("the stream ended", e)
        LinkState.Reason.NO_CONNECTION
    } catch (e: RelayException) {
        Logs.warn("the relay refused the stream: ${e.status} ${e.code}")
        if (e.status == 401 || e.status == 403) LinkState.Reason.NOT_ACCEPTED else LinkState.Reason.RELAY_ERROR
    }

    private fun opened() {
        heardElapsed = clock.elapsed()
        linkState.value = LinkState.Connected
    }

    private fun heard() {
        heardElapsed = clock.elapsed()
        heardAt.value = clock.now()
        onHeard()
    }

    private suspend fun handle(line: StreamLine, connection: Connection) {
        when (line.type) {
            // What follows will come again, so it is left for then.
            "roster" -> if (syncRoster(connection)) awaitCancellation()
            "envelope" -> receive(line, connection)
        }
    }

    private suspend fun receive(line: StreamLine, connection: Connection) {
        val envelope = line.envelope ?: return
        val replay = replays.get()
        var verdict = dispatcher.receive(envelope, line.receivedAt)
        if (verdict == Verdict.UNKNOWN_SENDER) {
            // If this fails the stream ends with the cursor unmoved, and the envelope comes again.
            val again = syncRoster(connection)
            // A live message does not come again.
            if (again && line.cursor > 0) awaitCancellation()
            verdict = dispatcher.receive(envelope, line.receivedAt)
            if (again) awaitCancellation()
        }
        if (verdict == Verdict.UNKNOWN_SENDER) Logs.warn("rejected an envelope: sender is not in the family")
        // The cursor may go down, after the relay has been restored from a backup. Live items have none.
        // If everything is about to be read again, this line must not move it on.
        if (line.cursor > 0) cursor.update { if (replays.get() == replay) line.cursor else it }
    }

    /** A Keystore that fails for a moment is treated like a network that fails for a moment: try again. */
    private suspend fun <T> signingAsIo(block: suspend () -> T): T = try {
        block()
    } catch (e: GeneralSecurityException) {
        throw IOException("could not sign", e)
    } catch (e: ProviderException) {
        throw IOException("could not sign", e)
    }

    companion object {
        /** The relay pings at least every 50 seconds. A minute late means the connection is dead. */
        const val SILENCE_MILLIS = 110_000L
        private const val SETTLED_MILLIS = 30_000L
    }
}
