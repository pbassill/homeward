package io.github.pbassill.homeward.store

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.FamilyInfo
import io.github.pbassill.homeward.contract.Peer
import io.github.pbassill.homeward.contract.Problems
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.protocol.DeviceName
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.Roster
import io.github.pbassill.homeward.core.protocol.RosterDevice
import io.github.pbassill.homeward.core.protocol.SignedRoster
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable

/**
 * Who this phone is. Readable before the first unlock. [roster] has been verified; nothing else may be
 * stored here. [signedRoster] is the form it came in, for a relay that has lost it.
 */
@Serializable
data class Identity(
    val family: String,
    val device: String,
    val role: Role,
    val relayUrl: String,
    val parentsPub: String,
    val roster: Roster,
    val signedRoster: SignedRoster,
)

/** The keys that open content. [parentsPriv] is null on a child phone. */
@Serializable
data class FamilySecrets(val familyKey: String, val parentsPriv: String? = null) {
    override fun toString(): String = "FamilySecrets"
}

/** This phone's place in the family: its identity, its keys and the roster. */
class FamilyStore(stores: Stores, private val problems: Problems, scope: CoroutineScope) {
    private val identityStore = stores.open("family-identity", StoreArea.DEVICE, Identity.serializer().nullable, null)
    private val secretStore = stores.open("family-secrets", StoreArea.PRIVATE, FamilySecrets.serializer().nullable, null)

    val identity: StateFlow<Identity?> get() = identityStore.value

    private val described = MutableStateFlow(describe(identityStore.value.value, secretStore.value.value))

    /** Up to date as soon as any function here that changes it returns. */
    val info: StateFlow<FamilyInfo?> = described.asStateFlow()

    init {
        // The first unlock changes what is readable without going through this class.
        scope.launch { secretStore.value.collect { describeAgain() } }
    }

    private fun describeAgain(): Unit = synchronized(described) {
        described.value = describe(identityStore.value.value, secretStore.value.value)
    }

    private suspend fun changing(change: suspend () -> Boolean): Boolean = change().also { describeAgain() }

    /** Null if not paired. Holds only what is usable right now: see [ContentKeys]. */
    fun contentKeys(): ContentKeys? {
        val identity = identityStore.value.value ?: return null
        val secrets = secretStore.value.value
        if (secrets == null && secretStore.ready.value) problems.set(StatusProblem.KEYS_UNAVAILABLE, true)
        return ContentKeys(secrets?.familyKey?.let(::bytes), ParentsKey(P256.decodePublic(identity.parentsPub), privateKey(secrets)))
    }

    /** Secrets first: an identity without its keys would look paired and read nothing. */
    suspend fun save(identity: Identity, secrets: FamilySecrets): Boolean {
        check(secretStore.ready.value) { "unlock the phone first" }
        return changing { secretStore.update { secrets } && identityStore.update { identity } }
    }

    /** [roster] must come from `Rosters.verifyNext` against the one held, given [signed]. */
    suspend fun updateRoster(roster: Roster, signed: SignedRoster): Boolean = changing {
        identityStore.update { current ->
            val newer = current?.takeIf { roster.family == it.family && roster.version > it.roster.version }
            newer?.copy(roster = roster, signedRoster = signed) ?: current
        }
    }

    suspend fun forget() {
        identityStore.update { null }
        if (secretStore.ready.value) secretStore.update { null }
        describeAgain()
    }

    private fun privateKey(secrets: FamilySecrets?) = secrets?.parentsPriv?.let { P256.decodePrivate(bytes(it)) }

    private fun bytes(text: String) = B64u.decode(text) ?: throw ProtocolException("a saved key is damaged")

    private fun describe(identity: Identity?, secrets: FamilySecrets?): FamilyInfo? {
        if (identity == null) return null
        val familyKey = secrets?.familyKey?.let(B64u::decode)
        fun peer(device: RosterDevice) = Peer(device.id, device.role, familyKey?.let { nameOf(device, identity.family, it) })
        val self = identity.roster.device(identity.device)?.let(::peer) ?: Peer(identity.device, identity.role, null)
        return FamilyInfo(
            family = identity.family,
            self = self,
            others = identity.roster.devices.filter { it.id != identity.device }.map(::peer),
            rosterVersion = identity.roster.version,
            relayUrl = identity.relayUrl,
        )
    }

    private fun nameOf(device: RosterDevice, family: String, familyKey: ByteArray): String? = try {
        DeviceName.open(device, family, familyKey)
    } catch (e: ProtocolException) {
        Logs.warn("could not open a phone's name", e)
        null
    }
}
