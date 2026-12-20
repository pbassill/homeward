package io.github.pbassill.homeward

import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeStores
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.crypto.PrivateKeySigner
import io.github.pbassill.homeward.core.crypto.Signer
import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.DeviceName
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.Envelope
import io.github.pbassill.homeward.core.protocol.EnvelopeCrypto
import io.github.pbassill.homeward.core.protocol.Header
import io.github.pbassill.homeward.core.protocol.Payload
import io.github.pbassill.homeward.core.protocol.PayloadCodec
import io.github.pbassill.homeward.core.protocol.Permissions
import io.github.pbassill.homeward.core.protocol.Role
import io.github.pbassill.homeward.core.protocol.Roster
import io.github.pbassill.homeward.core.protocol.RosterDevice
import io.github.pbassill.homeward.core.protocol.Rosters
import io.github.pbassill.homeward.core.protocol.SignedRoster
import io.github.pbassill.homeward.store.FamilySecrets
import io.github.pbassill.homeward.store.FamilyStore
import io.github.pbassill.homeward.store.Identity
import io.github.pbassill.homeward.store.KeyVault
import kotlinx.coroutines.CoroutineScope
import java.security.GeneralSecurityException

/** The Android Keystore does not exist on the JVM, so this keeps ordinary keys in memory. */
class SoftwareVault : KeyVault {
    private var signing: Signer? = null
    private var wrapping: ByteArray? = null

    /** Makes every use of a key fail, as a Keystore that is briefly unavailable does. */
    var broken = false

    override fun createSigningKey(): String {
        val pair = P256.generate()
        signing = PrivateKeySigner(pair.private)
        return B64u.encode(P256.encodePublic(pair.public))
    }

    override val signer = Signer { message -> working(signing).sign(message) }

    override fun wrap(plain: ByteArray): ByteArray {
        val key = wrapping ?: randomBytes(AesGcm.KEY_BYTES).also { wrapping = it }
        val nonce = AesGcm.newNonce()
        return nonce + AesGcm.seal(working(key), nonce, ByteArray(0), plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (broken) throw GeneralSecurityException("briefly unavailable")
        val key = wrapping ?: throw ProtocolException("no key")
        return AesGcm.open(key, wrapped.copyOf(AesGcm.NONCE_BYTES), ByteArray(0), wrapped.copyOfRange(AesGcm.NONCE_BYTES, wrapped.size))
    }

    override fun deleteAll() {
        signing = null
        wrapping = null
    }

    private fun <T> working(key: T?): T = key.takeUnless { broken } ?: throw GeneralSecurityException("no key")
}

class TestPhone(val role: Role, val id: String = Ids.random()) {
    val vault = SoftwareVault()
    val signPub = vault.createSigningKey()

    fun listed(family: String, familyKey: ByteArray): RosterDevice {
        val name = DeviceName.seal("Phone", family, id, familyKey)
        return RosterDevice(id, role, signPub, name.nonce, name.ct)
    }
}

/** Two parents and two children who are already paired. */
class TestFamily {
    val id = Ids.random()
    val familyKey = randomBytes(AesGcm.KEY_BYTES)
    val parentsPair = P256.generate()
    val parent1 = TestPhone(Role.PARENT)
    val parent2 = TestPhone(Role.PARENT)
    val child1 = TestPhone(Role.CHILD)
    val child2 = TestPhone(Role.CHILD)
    val roster = roster(1, listOf(parent1, parent2, child1, child2))

    fun roster(version: Long, phones: List<TestPhone>) =
        Roster(1, id, version, 1_760_000_000_000, phones.map { it.listed(id, familyKey) })

    fun signed(roster: Roster = this.roster, by: TestPhone = parent1): SignedRoster = Rosters.sign(roster, by.id, by.vault.signer)

    fun identity(phone: TestPhone, relayUrl: String = "https://relay.example.org", roster: Roster = this.roster) =
        Identity(id, phone.id, phone.role, relayUrl, B64u.encode(P256.encodePublic(parentsPair.public)), roster, signed(roster))

    fun secrets(phone: TestPhone) = FamilySecrets(
        B64u.encode(familyKey),
        if (phone.role == Role.PARENT) B64u.encode(P256.encodePrivate(parentsPair.private)) else null,
    )

    /** What [phone] has saved about the family. */
    suspend fun store(
        phone: TestPhone,
        scope: CoroutineScope,
        stores: FakeStores = FakeStores(),
        relayUrl: String = "https://relay.example.org",
        roster: Roster = this.roster,
    ): FamilyStore = FamilyStore(stores, FakeProblems(), scope).also { check(it.save(identity(phone, relayUrl, roster), secrets(phone))) }

    fun envelope(
        from: TestPhone,
        to: String,
        payload: Payload,
        clock: FakeClock = FakeClock(),
        family: String = id,
        retain: String = Permissions.retainFor(payload),
    ): Envelope = envelope(from, to, PayloadCodec.encode(payload), retain, clock, family)

    fun envelope(
        from: TestPhone,
        to: String,
        plain: ByteArray,
        retain: String,
        clock: FakeClock = FakeClock(),
        family: String = id,
    ): Envelope {
        val header = Header(family, from.id, to, retain, clock.now())
        return if (to == Address.PARENTS) {
            EnvelopeCrypto.sealToParents(header, plain, parentsPair.public, from.vault.signer)
        } else {
            EnvelopeCrypto.sealWithFamilyKey(header, plain, familyKey, from.vault.signer)
        }
    }

    /** Opens an envelope as any parent phone would. */
    fun openAsParent(envelope: Envelope): ByteArray =
        EnvelopeCrypto.open(envelope, ContentKeys(familyKey, ParentsKey(parentsPair.public, parentsPair.private)))
}
