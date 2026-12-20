package io.github.pbassill.homeward.location

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.Incoming
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.math.abs

/** [LocationControl] on a child phone. On a parent phone it does nothing. */
class ChildLocation(
    private val fixes: FixSource,
    private val family: Family,
    private val link: Link,
    private val clock: Clock,
    private val problems: Problems,
    private val scope: CoroutineScope,
    stores: Stores,
    /** Whether the parents have taken Homeward's control off this phone. Then it is followed only during an SOS. */
    private val released: Flow<Boolean> = flowOf(false),
) : LocationControl {
    private val state = MutableStateFlow(LocationMode.IDLE)
    override val mode = state.asStateFlow()
    private val place = MutableStateFlow<Loc?>(null)
    override val last = place.asStateFlow()

    private var sos = false

    /** When each parent last asked to watch, by the clock of that parent's phone. */
    private val watches =
        stores.open("watch-times", StoreArea.DEVICE, MapSerializer(String.serializer(), Long.serializer()), emptyMap())
    private val watchLock = Mutex()

    /** When the parent's lease runs out, by the clock that never jumps. */
    private val leaseEnd = MutableStateFlow(0L)

    @Volatile
    private var fixedAt: Long? = null

    /** Call once. It runs for as long as the process does. */
    fun start() {
        scope.launch {
            combine(family.info, released, state) { info, released, mode ->
                info?.self?.role == Role.CHILD && (!released || mode == LocationMode.SOS)
            }.distinctUntilChanged().collectLatest { if (it) follow() else fixes.stop() }
        }
        scope.launch {
            leaseEnd.collectLatest { end ->
                decide()
                delay((end - clock.elapsed()).coerceAtLeast(0))
                decide()
            }
        }
        scope.launch { report() }
    }

    override fun watchUntil(until: Long) {
        leaseEnd.value = clock.elapsed() + (until - clock.now()).coerceIn(0, Payload.Watch.MAX_LEASE_MILLIS)
        decide()
    }

    override fun setSos(active: Boolean) {
        synchronized(this) { sos = active }
        decide()
    }

    /**
     * The two phones' clocks may differ, so what counts is how long the parent asked for. A relay could send old
     * requests again to run the battery down, so only a new one counts.
     */
    suspend fun onWatch(incoming: Incoming): Unit = watchLock.withLock {
        val watch = incoming.payload as? Payload.Watch ?: return
        val now = clock.now()
        val from = incoming.from.id
        val sentAt = incoming.sentAt
        if (abs(now - sentAt) > WATCH_CLOCKS_DIFFER_MILLIS || sentAt <= (watches.value.value[from] ?: Long.MIN_VALUE)) {
            return Logs.warn("ignored a request to watch that is not new")
        }
        watches.update { known ->
            val parents = family.info.value?.parents.orEmpty().mapTo(HashSet()) { it.id }
            known.filterKeys { it in parents } + (from to sentAt)
        }
        watchUntil(Payload.Watch(watch.until + (now - sentAt)).leaseEnd(now))
    }

    private val watched get() = clock.elapsed() < leaseEnd.value

    private fun decide() = synchronized(this) { state.value = LocationRules.modeOf(sos, watched) }

    private suspend fun follow() {
        if (place.value == null) place.value = fixes.lastKnown()?.takeIf { it.isValid() }
        state.collectLatest { hold(it) }
    }

    /** Keeps asking in one mode, and asks again when nothing comes. */
    private suspend fun hold(mode: LocationMode) {
        val patience = if (mode == LocationMode.IDLE) IDLE_PATIENCE_MILLIS else PATIENCE_MILLIS
        while (true) {
            val switches = fixes.changes.value
            val problem = ask(mode)
            StatusProblem.LOCATION_PERMISSION_MISSING.let { problems.set(it, problem == it) }
            StatusProblem.LOCATION_OFF.let { problems.set(it, problem == it) }
            val askedAt = clock.elapsed()
            do {
                val switched = withTimeoutOrNull(if (problem == null) patience else RETRY_MILLIS) { fixes.changes.first { it != switches } } != null
                val heard = fixedAt.let { it != null && it >= askedAt && clock.elapsed() - it < patience }
                if (!switched && !heard && problem == null) problems.set(StatusProblem.LOCATION_NO_FIX, true)
            } while (!switched && heard)
        }
    }

    private fun ask(mode: LocationMode): StatusProblem? = try {
        fixes.request(mode, ::onFix)
    } catch (e: RuntimeException) {
        Logs.warn("could not ask for places", e)
        StatusProblem.LOCATION_OFF
    }

    private fun onFix(loc: Loc) {
        fixedAt = clock.elapsed()
        problems.set(StatusProblem.LOCATION_NO_FIX, false)
        // The processor may have slept through the end of the lease.
        decide()
        if (LocationRules.isBetter(place.value, loc)) place.value = loc
    }

    private suspend fun report() {
        var saved: Loc? = null
        var savedAt: Long? = null
        var liveAt: Long? = null
        place.filterNotNull().collect { loc ->
            if (released.first() && state.value != LocationMode.SOS) return@collect
            fun since(at: Long?) = at?.let { clock.elapsed() - it }
            if (LocationRules.shouldSendLive(since(liveAt), watched) && send(Payload.LocationTrack(loc))) liveAt = clock.elapsed()
            if (LocationRules.shouldSave(saved, since(savedAt), loc, watched) && send(Payload.Location(loc))) {
                saved = loc
                savedAt = clock.elapsed()
            }
        }
    }

    private suspend fun send(payload: Payload): Boolean = try {
        link.send(payload, Address.PARENTS)
        true
    } catch (e: RuntimeException) {
        currentCoroutineContext().ensureActive()
        // The next place comes soon.
        Logs.warn("could not send a place", e)
        false
    }

    private companion object {
        const val PATIENCE_MILLIS = 60_000L
        const val IDLE_PATIENCE_MILLIS = 45 * 60_000L
        const val RETRY_MILLIS = 30_000L

        /** As in PROTOCOL 6. */
        const val WATCH_CLOCKS_DIFFER_MILLIS = 10 * 60_000L
    }
}
