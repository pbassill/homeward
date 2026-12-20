package io.github.pbassill.homeward.pairing

import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.contract.AddPhoneState
import io.github.pbassill.homeward.contract.Clock
import io.github.pbassill.homeward.contract.DeviceOwnership
import io.github.pbassill.homeward.contract.Family
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.Pairing
import io.github.pbassill.homeward.contract.PairingError
import io.github.pbassill.homeward.contract.PairingException
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.DeviceName
import io.github.pbassill.homeward.core.protocol.JoinMac
import io.github.pbassill.homeward.core.protocol.PairingCode
import io.github.pbassill.homeward.core.protocol.RelayUrl
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.Roster
import io.github.pbassill.homeward.core.protocol.RosterDevice
import io.github.pbassill.homeward.core.protocol.Rosters
import io.github.pbassill.homeward.core.protocol.SignedRoster
import io.github.pbassill.homeward.link.Connection
import io.github.pbassill.homeward.link.JoinRequest
import io.github.pbassill.homeward.link.JoinStatus
import io.github.pbassill.homeward.link.RelayApi
import io.github.pbassill.homeward.link.RelayException
import io.github.pbassill.homeward.link.isWorthRetrying
import io.github.pbassill.homeward.store.FamilySecrets
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.Identity
import io.github.pbassill.homeward.store.KeyVault
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * Starting, joining and changing a family (PROTOCOL 5 and 8.2).
 *
 * @property wipe forgets everything on this phone that belongs to the family.
 */
class PairingManager(
    private val store: FamilyStore,
    private val vault: KeyVault,
    private val ownership: DeviceOwnership,
    private val clock: Clock,
    private val allowLoopbackHttp: Boolean,
    private val newApi: (relayUrl: String) -> RelayApi,
    private val connection: () -> Connection,
    private val refreshRoster: suspend () -> Unit,
    private val wipe: suspend () -> Unit,
    private val pollMillis: Long = 2_000,
) : Pairing, Family {
    private val rosterChanges = Mutex()
    override val info get() = store.info

    override suspend fun createFamily(relayUrl: String, setupToken: String, phoneName: String): Unit = translating {
        requireUnpaired()
        val url = RelayUrl.normalise(withScheme(relayUrl), allowLoopbackHttp) ?: fail(PairingError.BAD_RELAY_ADDRESS)
        val family = Ids.random()
        val device = Ids.random()
        val familyKey = randomBytes(AesGcm.KEY_BYTES)
        val parents = P256.generate()
        val signPub = vault.createSigningKey()
        val self = listed(device, Role.PARENT, signPub, phoneName, family, familyKey)
        val roster = Roster(v = 1, family = family, version = 1, ts = clock.now(), devices = listOf(self))
        val signed = Rosters.sign(roster, device, vault.signer)
        val secrets = FamilySecrets(B64u.encode(familyKey), B64u.encode(P256.encodePrivate(parents.private)))
        val parentsPub = B64u.encode(P256.encodePublic(parents.public))
        val identity = Identity(family, device, Role.PARENT, url, parentsPub, roster, signed)
        // If the app closed between these two, the relay would hold a family that nobody can open.
        withContext(NonCancellable) {
            startOnRelay(url, setupToken, signed)
            save(identity, secrets)
        }
    }

    private suspend fun startOnRelay(url: String, setupToken: String, signed: SignedRoster) {
        try {
            // A header may hold only visible ASCII, and the HTTP library rejects anything else with a crash.
            if (setupToken.isEmpty() || setupToken.any { it !in '!'..'~' }) fail(PairingError.WRONG_SETUP_TOKEN)
            newApi(url).createFamily(setupToken, signed)
        } catch (e: RelayException) {
            fail(if (e.status == 401) PairingError.WRONG_SETUP_TOKEN else errorFor(e), e)
        }
    }

    override fun addPhone(role: Role, phoneName: String): Flow<AddPhoneState> = flow {
        try {
            translating {
                val join = startJoin(role, phoneName)
                emit(AddPhoneState.ShowCode(join.encode(), join.expiresAt))
                val request = awaitRequest(join)
                addToRoster(join, request, phoneName)
                emit(AddPhoneState.Added(checkNotNull(request.device)))
            }
        } catch (e: PairingException) {
            emit(AddPhoneState.Failed(e.error))
        }
    }

    override suspend fun join(qrText: String): Role = translating {
        requireUnpaired()
        val code = try {
            PairingCode.parse(qrText.trim(), allowLoopbackHttp)
        } catch (e: ProtocolException) {
            fail(PairingError.BAD_CODE, e)
        }
        if (code.isExpired(clock.now())) fail(PairingError.CODE_EXPIRED)
        if (code.role == Role.CHILD && !ownership.isDeviceOwner()) fail(PairingError.NOT_DEVICE_OWNER)

        val device = Ids.random()
        val signPub = vault.createSigningKey()
        val secret = checkNotNull(B64u.decode(code.joinSecret))
        val api = newApi(code.relay)
        val request = JoinRequest(device, signPub, JoinMac.compute(secret, code.family, code.joinId, device, signPub))
        retrying(code.expiresAt) { api.requestJoin(code.joinId, request) }
        val signed = awaitRoster(api, code)
        val roster = try {
            Rosters.verifyFirst(signed, code.family, code.issuer, code.issuerPub)
        } catch (e: ProtocolException) {
            fail(PairingError.BAD_ROSTER, e)
        }
        val self = roster.device(device)
        if (self?.signPub != signPub || self.role != code.role) fail(PairingError.BAD_ROSTER)
        val url = checkNotNull(RelayUrl.normalise(code.relay, allowLoopbackHttp))
        val secrets = FamilySecrets(code.familyKey, code.parentsPriv)
        val identity = Identity(code.family, device, code.role, url, code.parentsPub, roster, signed)
        withContext(NonCancellable) { save(identity, secrets) }
        code.role
    }

    override suspend fun remove(peerId: String): Unit = translating {
        val me = requireParent()
        if (peerId == me.device) fail(PairingError.NOT_ALLOWED)
        changeRoster { roster -> roster.devices.filter { it.id != peerId }.takeIf { it.size < roster.devices.size } }
    }

    override suspend fun leave() = wipe()

    private suspend fun startJoin(role: Role, phoneName: String): PairingCode {
        val me = requireParent()
        if (me.roster.devices.size >= Roster.MAX_DEVICES) fail(PairingError.TOO_MANY_PHONES)
        requireGoodName(phoneName)
        val keys = store.contentKeys()
        val familyKey = keys?.familyKey ?: fail(PairingError.NOT_ALLOWED)
        val parentsPriv = keys.parents.private ?: fail(PairingError.NOT_ALLOWED)
        val issuerPub = me.roster.device(me.device)?.signPub ?: fail(PairingError.NOT_ALLOWED)
        val code = PairingCode(
            v = 1,
            relay = me.relayUrl,
            family = me.family,
            joinId = Ids.random(),
            joinSecret = B64u.encode(randomBytes(PairingCode.SECRET_BYTES)),
            issuer = me.device,
            issuerPub = issuerPub,
            role = role,
            familyKey = B64u.encode(familyKey),
            parentsPub = me.parentsPub,
            parentsPriv = if (role == Role.PARENT) B64u.encode(P256.encodePrivate(parentsPriv)) else null,
            expiresAt = clock.now() + CODE_MILLIS,
        )
        with(connection()) { sessions.with { api.createJoin(it, code.joinId) } }
        return code
    }

    /** Waits for a phone to answer, and believes it only if it proves that it saw the code. */
    private suspend fun awaitRequest(code: PairingCode): JoinStatus {
        val secret = checkNotNull(B64u.decode(code.joinSecret))
        while (true) {
            val status = retrying(code.expiresAt) { with(connection()) { sessions.with { api.joinStatus(it, code.joinId) } } }
            if (status.state == "requested") {
                val device = status.device.orEmpty()
                val signPub = status.signPub.orEmpty()
                val sawCode = Ids.isValid(device) && P256.isValidPublic(signPub) &&
                    JoinMac.verify(status.mac.orEmpty(), secret, code.family, code.joinId, device, signPub)
                if (!sawCode) fail(PairingError.WRONG_PHONE)
                return status
            }
            pause(code.expiresAt)
        }
    }

    private suspend fun awaitRoster(api: RelayApi, code: PairingCode): SignedRoster {
        while (true) {
            retrying(code.expiresAt) { api.joinRoster(code.joinId) }?.let { return it }
            pause(code.expiresAt)
        }
    }

    /** The role comes from our own record of the join, never from the phone that answered. */
    private suspend fun addToRoster(code: PairingCode, request: JoinStatus, phoneName: String) {
        val familyKey = checkNotNull(B64u.decode(code.familyKey))
        val added = listed(
            checkNotNull(request.device), code.role, checkNotNull(request.signPub), phoneName, code.family, familyKey,
        )
        changeRoster { roster -> (roster.devices + added).takeIf { roster.device(added.id) == null } }
    }

    /** Signs and publishes the next roster. If the other parent got there first, starts again from theirs. */
    private suspend fun changeRoster(change: (Roster) -> List<RosterDevice>?): Unit = rosterChanges.withLock {
        repeat(ROSTER_ATTEMPTS) {
            val me = requireParent()
            val devices = change(me.roster) ?: return
            if (devices.size > Roster.MAX_DEVICES) fail(PairingError.TOO_MANY_PHONES)
            val next = me.roster.copy(version = me.roster.version + 1, ts = clock.now(), devices = devices)
            val signed = Rosters.sign(next, me.device, vault.signer)
            try {
                with(connection()) { sessions.with { api.putRoster(it, signed) } }
                if (!store.updateRoster(next, signed)) fail(PairingError.STORAGE)
                return
            } catch (e: RelayException) {
                if (e.status != 409) throw e
            }
            refreshRoster()
        }
        fail(PairingError.RELAY_REFUSED)
    }

    private fun listed(id: String, role: Role, signPub: String, name: String, family: String, familyKey: ByteArray): RosterDevice {
        val sealed = DeviceName.seal(requireGoodName(name), family, id, familyKey)
        return RosterDevice(id, role, signPub, sealed.nonce, sealed.ct)
    }

    private fun requireGoodName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME_CHARS) fail(PairingError.BAD_NAME)
        return trimmed
    }

    private fun withScheme(address: String) = address.trim().let { if ("://" in it) it else "https://$it" }

    private fun requireUnpaired() {
        if (store.identity.value != null) fail(PairingError.ALREADY_PAIRED)
    }

    private fun requireParent(): Identity =
        store.identity.value?.takeIf { it.role == Role.PARENT } ?: fail(PairingError.NOT_ALLOWED)

    private suspend fun save(identity: Identity, secrets: FamilySecrets) {
        if (!store.save(identity, secrets)) fail(PairingError.STORAGE)
        Logs.info("paired")
    }

    private suspend fun pause(deadline: Long) {
        if (clock.now() >= deadline) fail(PairingError.CODE_EXPIRED)
        delay(pollMillis)
    }

    /** Rides out a weak signal, for as long as the code is valid. */
    private suspend fun <T> retrying(deadline: Long, call: suspend () -> T): T {
        while (true) {
            try {
                return call()
            } catch (e: IOException) {
                if (clock.now() >= deadline) throw e
            } catch (e: RelayException) {
                if (!isWorthRetrying(e.status) || clock.now() >= deadline) throw e
            }
            delay(pollMillis)
        }
    }

    private suspend fun <T> translating(block: suspend () -> T): T = try {
        block()
    } catch (e: IOException) {
        fail(PairingError.OFFLINE, e)
    } catch (e: RelayException) {
        fail(errorFor(e), e)
    } catch (e: LinkException) {
        fail(PairingError.NOT_ALLOWED, e)
    } catch (e: ProtocolException) {
        fail(PairingError.BAD_ROSTER, e)
    } catch (e: GeneralSecurityException) {
        fail(PairingError.STORAGE, e)
    } catch (e: ProviderException) {
        fail(PairingError.STORAGE, e)
    }

    private fun errorFor(e: RelayException): PairingError = when {
        e.status == 404 -> PairingError.CODE_EXPIRED
        e.status in 300..399 || e.status >= 500 -> PairingError.OFFLINE
        else -> PairingError.RELAY_REFUSED
    }

    private fun fail(error: PairingError, cause: Throwable? = null): Nothing = throw PairingException(error, cause)

    private companion object {
        const val CODE_MILLIS = 10 * 60_000L
        const val MAX_NAME_CHARS = 40
        const val ROSTER_ATTEMPTS = 3
    }
}
