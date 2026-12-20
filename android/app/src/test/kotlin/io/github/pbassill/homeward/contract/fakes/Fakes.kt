package io.github.pbassill.homeward.contract.fakes

import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.AlertHistory
import io.github.pbassill.homeward.contract.ApplyResult
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.DeviceOwnership
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.FamilyChange
import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.contract.Guard
import io.github.pbassill.homeward.contract.GuardHealth
import io.github.pbassill.homeward.contract.Link
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.LinkState
import io.github.pbassill.homeward.contract.LocationControl
import io.github.pbassill.homeward.contract.LocationMode
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.MediaUpload
import io.github.pbassill.homeward.contract.Message
import io.github.pbassill.homeward.contract.MessageHistory
import io.github.pbassill.homeward.contract.Pairing
import io.github.pbassill.homeward.contract.PairingError
import io.github.pbassill.homeward.contract.PairingException
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.PeerState
import io.github.pbassill.homeward.contract.PeerStates
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.Queued
import io.github.pbassill.homeward.contract.Recording
import io.github.pbassill.homeward.contract.ReleaseResult
import io.github.pbassill.homeward.contract.Shared
import io.github.pbassill.homeward.contract.SosState
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.contract.UploadBacklog
import io.github.pbassill.homeward.contract.ValueStore
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.policy.Policy
import io.github.pbassill.homeward.core.protocol.Loc
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer

/** Stands still until told to move. Moving it moves both clocks, as real time would. */
class FakeClock(var wall: Long = 1_760_000_000_000, var sinceBoot: Long = 1_000_000) : Clock {
    override fun now() = wall
    override fun elapsed() = sinceBoot

    fun advance(millis: Long) {
        wall += millis
        sinceBoot += millis
    }
}

class FakeProblems : Problems {
    override val current = MutableStateFlow(emptySet<StatusProblem>())

    override fun set(problem: StatusProblem, present: Boolean) {
        current.update { if (present) it + problem else it - problem }
    }
}

/** Records what was sent. [accepting] is whether the relay would have taken it. */
class FakeLink : Link {
    data class Sent(val id: String, val payload: Payload, val to: String)

    val sent = mutableListOf<Sent>()
    var accepting = true
    var saving = true
    var roundTrip = true

    /** Set it to make the next calls to [send] throw. */
    var failure: IllegalStateException? = null
    override val state = MutableStateFlow<LinkState>(LinkState.Connected)
    override val lastHeardAt = MutableStateFlow<Long?>(null)
    override val clockAhead = MutableStateFlow(0L)

    val payloads: List<Payload> get() = sent.map { it.payload }

    override suspend fun send(payload: Payload, to: String): Queued {
        failure?.let { throw it }
        return Queued(Ids.random(), saving).also { sent += Sent(it.id, payload, to) }
    }

    override suspend fun awaitAccepted(id: String, timeoutMillis: Long) = accepting

    override suspend fun checkRoundTrip() = roundTrip
}

class FakeStores : Stores {
    private val open = mutableMapOf<String, FakeValueStore<*>>()

    /** Whether [StoreArea.PRIVATE] stores are ready, as they are after the first unlock. */
    var unlocked = true
        set(value) {
            field = value
            open.values.filter { it.area == StoreArea.PRIVATE }.forEach { it.show(value) }
        }

    /** Makes every save fail, as a full disk does. */
    var full = false

    @Suppress("UNCHECKED_CAST")
    override fun <T> open(name: String, area: StoreArea, serializer: KSerializer<T>, default: T): ValueStore<T> =
        open.getOrPut(name) { FakeValueStore(area, default, unlocked || area == StoreArea.DEVICE) { full } } as ValueStore<T>
}

class FakeValueStore<T>(val area: StoreArea, private val default: T, isReady: Boolean, private val full: () -> Boolean) : ValueStore<T> {
    private val saved = MutableStateFlow(default)
    override val value = MutableStateFlow(default)
    override val ready = MutableStateFlow(isReady)

    fun show(readable: Boolean) {
        value.value = if (readable) saved.value else default
        ready.value = readable
    }

    override suspend fun update(change: (T) -> T): Boolean {
        check(ready.value) { "not unlocked yet" }
        saved.value = change(value.value)
        value.value = saved.value
        return !full()
    }
}

class FakeFamily(info: FamilyInfo? = null) : Family {
    override val info = MutableStateFlow(info)

    override suspend fun remove(peerId: String) {
        info.update { family -> family?.copy(others = family.others.filter { it.id != peerId }) }
    }

    override suspend fun acknowledge(changes: List<FamilyChange>) {
        info.update { it?.copy(changes = it.changes - changes.toSet()) }
    }

    companion object {
        /** Two parents and two children, seen from a phone with [role]. */
        fun of(role: Role): FakeFamily {
            val phones = listOf(
                Peer(Ids.random(), Role.PARENT, "Parent 1"),
                Peer(Ids.random(), Role.PARENT, "Parent 2"),
                Peer(Ids.random(), Role.CHILD, "Child 1"),
                Peer(Ids.random(), Role.CHILD, "Child 2"),
            )
            val self = phones.first { it.role == role }
            return FakeFamily(FamilyInfo(Ids.random(), self, phones - self, 4, "https://relay.example.org"))
        }
    }
}

class FakeMessages : MessageHistory {
    override val messages = MutableStateFlow(emptyList<Message>())
    val seen = mutableListOf<String>()

    override suspend fun send(text: String, urgent: Boolean, to: String): Queued {
        val id = Ids.random()
        messages.update { listOf(Message(id, "self", to, text, urgent, 0, seenHere = true)) + it }
        return Queued(id, true)
    }

    override suspend fun markSeen(id: String) {
        seen += id
    }
}

class FakeAlerts : AlertHistory {
    override val alerts = MutableStateFlow(emptyList<Alert>())
    override val maybeWaiting = MutableStateFlow(false)
    val seen = mutableListOf<String>()

    override suspend fun markSeen(sosId: String) {
        seen += sosId
    }

    val endedAgain = mutableListOf<String>()
    var sharedEnds = 0

    override suspend fun end(sosId: String) {
        alerts.update { all -> all.map { if (it.sosId == sosId) it.copy(endedAt = 1) else it } }
    }

    override suspend fun endAgain(sosId: String) {
        endedAgain += sosId
    }

    override suspend fun shareEnds() {
        sharedEnds++
    }
}

class FakePeerStates : PeerStates {
    override val states = MutableStateFlow(emptyMap<String, PeerState>())
}

class FakeMediaUpload : MediaUpload {
    class Segment(val sosId: String, val track: MediaTrack, val seq: Int, val startedAt: Long, val plain: ByteArray)

    val segments = mutableListOf<Segment>()
    var hasRoom = true
    override val backlog = MutableStateFlow(UploadBacklog())

    override suspend fun submit(sosId: String, track: MediaTrack, seq: Int, startedAt: Long, plain: ByteArray): Boolean {
        if (hasRoom) segments += Segment(sosId, track, seq, startedAt, plain)
        return hasRoom
    }
}

class FakeMediaDownload : MediaDownload {
    val contents = linkedMapOf<MediaItem, ByteArray>()
    var failure: LinkException.Reason? = null

    private fun check() = failure?.let { throw LinkException(it) }

    override suspend fun recordings(): List<Recording> {
        check()
        return contents.entries.groupBy { it.key.sosId to it.key.device }.map { (key, items) ->
            Recording(key.first, key.second, items.size, items.sumOf { it.key.size }, items.maxOf { it.key.startedAt })
        }
    }

    override suspend fun list(sosId: String, after: Long): List<MediaItem> {
        check()
        return contents.keys.filter { it.sosId == sosId && it.index > after }
    }

    override suspend fun open(item: MediaItem): ByteArray {
        check()
        return contents[item] ?: throw LinkException(LinkException.Reason.REFUSED)
    }

    override suspend fun deleteAll(sosId: String) {
        check()
        contents.keys.removeAll { it.sosId == sosId }
    }

    override suspend fun deleteFrom(device: String) {
        check()
        contents.keys.removeAll { it.device == device }
    }
}

class FakeGuard : Guard {
    override val health = MutableStateFlow(GuardHealth(deviceOwner = true, filter = null, policyVersion = 0, problems = emptySet()))
    val applied = mutableListOf<Policy>()
    var applyResult = ApplyResult.APPLIED
    var releaseResult: ReleaseResult = ReleaseResult.Released
    var rechecks = 0

    override suspend fun apply(policy: Policy): ApplyResult {
        if (applyResult == ApplyResult.APPLIED) applied += policy
        return applyResult
    }

    override suspend fun recheck() {
        rechecks++
    }

    override suspend fun release(recoveryCode: String) = releaseResult
}

class FakeLocation : LocationControl {
    override val mode = MutableStateFlow(LocationMode.IDLE)
    override val last = MutableStateFlow<Loc?>(null)
    var watchedUntil: Long? = null

    override fun watchUntil(until: Long) {
        watchedUntil = until
        if (mode.value == LocationMode.IDLE) mode.value = LocationMode.WATCHED
    }

    override fun setSos(active: Boolean) {
        mode.value = if (active) LocationMode.SOS else LocationMode.IDLE
    }
}

/** Follows the same rules as the real one, in memory. [saving] is what its functions return. */
class FakeSosState : SosState {
    override val active = MutableStateFlow<ActiveSos?>(null)
    var saving = true

    override fun begin(sos: ActiveSos): Boolean {
        active.value = sos
        return saving
    }

    override fun update(sosId: String, change: (ActiveSos) -> ActiveSos): Boolean {
        val current = active.value?.takeIf { it.sosId == sosId } ?: return false
        active.value = change(current)
        return saving
    }

    override fun end(sosId: String): Boolean {
        if (active.value?.sosId != sosId) return false
        active.value = null
        return true
    }
}

class FakePairing : Pairing {
    var error: PairingError? = null
    var joinedAs = Role.PARENT
    var states = listOf<AddPhoneState>()
    var left = false

    private fun check() = error?.let { throw PairingException(it) }

    override suspend fun createFamily(relayUrl: String, setupToken: String, phoneName: String) {
        check()
    }

    override fun addPhone(role: Role, phoneName: String): Flow<AddPhoneState> = flowOf(*states.toTypedArray())

    override suspend fun join(qrText: String): Role {
        check()
        return joinedAs
    }

    override suspend fun leave() {
        left = true
    }
}

class FakeOwnership(var owner: Boolean = true) : DeviceOwnership {
    override fun isDeviceOwner() = owner
}

/** Everything fake. Replace one part with the real one to test it against the rest. */
class FakeGraph(
    override val scope: CoroutineScope,
    role: Role,
    override val clock: FakeClock = FakeClock(),
    override val family: FakeFamily = FakeFamily.of(role),
) : Graph {
    override val link = FakeLink()
    override val messages = FakeMessages()
    override val alerts = FakeAlerts()
    override val peerStates = FakePeerStates()
    override val mediaUpload = FakeMediaUpload()
    override val mediaDownload = FakeMediaDownload()
    override val sosState = FakeSosState()
    override val stores = FakeStores()
    override val problems = FakeProblems()
    override val pairing = FakePairing()
    override val ownership = FakeOwnership()
    override val guard = FakeGuard()
    override val location = FakeLocation()
    override val shared = Shared()
}
