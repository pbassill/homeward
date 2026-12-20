package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.assertRefused
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.crypto.ParentsSeal
import io.github.pbassill.homeward.core.crypto.PrivateKeySigner
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.crypto.hkdfSha256
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.encoding.Ids
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair

/** Every case the relay's code produced, good and bad, must come out the same here. */
class SharedVectorsTest {
    private val vectors = SharedVectors.load()
    private val family = vectors.keys.family
    private val parentsPub = P256.decodePublic(vectors.keys.parentsPub)

    private fun bytes(text: String) = checkNotNull(B64u.decode(text)) { "vector is not base64url" }
    private fun keys(familyKey: String, parentsPriv: String) =
        ContentKeys(bytes(familyKey), ParentsKey(parentsPub, P256.decodePrivate(bytes(parentsPriv))))

    private fun signerOf(device: String) =
        PrivateKeySigner(P256.decodePrivate(bytes(vectors.keys.devices.first { it.id == device }.signPriv)))

    private fun senderFrom(ephemeralPriv: String, epk: String) =
        ParentsSeal.Sender(parentsPub, KeyPair(P256.decodePublic(epk), P256.decodePrivate(bytes(ephemeralPriv))))

    @Test
    fun `keys belong together`() {
        assertTrue(P256.isPair(P256.decodePrivate(bytes(vectors.keys.parentsPriv)), parentsPub))
        assertTrue(Ids.isValid(family))
        vectors.keys.devices.forEach {
            assertTrue(it.label, Ids.isValid(it.id))
            assertTrue(it.label, P256.isPair(P256.decodePrivate(bytes(it.signPriv)), P256.decodePublic(it.signPub)))
        }
    }

    @Test
    fun `envelopes verify and open`() {
        val keys = keys(vectors.keys.familyKey, vectors.keys.parentsPriv)
        assertTrue(vectors.envelopes.isNotEmpty())
        for (case in vectors.envelopes) {
            case.envelope.validate()
            assertEquals(case.name, case.header, case.envelope.header())
            assertEquals(case.name, case.signedString, case.envelope.signedString())
            assertTrue(case.name, EnvelopeCrypto.verify(case.envelope, P256.decodePublic(case.signPub)))
            assertEquals(case.name, case.plaintext, EnvelopeCrypto.open(case.envelope, keys).decodeToString())
        }
    }

    @Test
    fun `sealing with the same random values gives the same envelope`() {
        for (case in vectors.envelopes) {
            val expected = case.envelope
            val header = Header(expected.family, expected.from, expected.to, expected.retain, expected.ts, expected.id)
            val nonce = bytes(expected.nonce)
            val plain = case.plaintext.toByteArray()
            val signer = signerOf(expected.from)
            val sealed = if (expected.key == "F") {
                EnvelopeCrypto.seal(header, SealKey.F, "", bytes(vectors.keys.familyKey), nonce, plain, signer)
            } else {
                EnvelopeCrypto.sealToParents(header, plain, senderFrom(case.ephemeralPriv, expected.epk), nonce, signer)
            }
            // ECDSA signatures differ every time, so compare the rest.
            assertEquals(case.name, expected.copy(sig = ""), sealed.copy(sig = ""))
            assertTrue(case.name, EnvelopeCrypto.verify(sealed, P256.decodePublic(case.signPub)))
        }
    }

    @Test
    fun `envelope payloads are ones we understand`() {
        for (case in vectors.envelopes.filter { it.plaintext.isNotEmpty() }) {
            val parsed = PayloadCodec.decode(case.plaintext.toByteArray(), case.envelope.ts)
            assertTrue(case.name, parsed is ParsedPayload.Known)
        }
    }

    @Test
    fun `key derivation matches`() = with(vectors.hkdf) {
        val z = P256.agree(P256.decodePrivate(bytes(ephemeralPriv)), P256.decodePublic(parentsPub))
        assertEquals(this.z, B64u.encode(z))
        assertEquals(salt, B64u.encode(bytes(epk) + bytes(parentsPub)))
        assertEquals(key, B64u.encode(hkdfSha256(z, bytes(salt), info.toByteArray(), 32)))
        assertEquals(key, B64u.encode(senderFrom(ephemeralPriv, epk).key))
    }

    @Test
    fun `signatures are judged the same`() {
        for (case in vectors.signatures + vectors.auth) {
            val ok = Signatures.verify(P256.decodePublic(case.signPub), case.message.toByteArray(), bytes(case.sig))
            assertEquals(case.name, case.valid, ok)
        }
    }

    @Test
    fun `session text matches`() {
        val child = vectors.keys.devices.first { it.signPub == vectors.auth.signPub }
        assertEquals(vectors.auth.message, authString(family, child.id, vectors.auth.message.substringAfterLast('\n')))
    }

    @Test
    fun `roster chain is judged the same`() {
        val cases = vectors.roster
        assertEquals(cases.signedString, cases.held.signedString())
        assertEquals(cases.heldBody, bytes(cases.held.body).decodeToString())
        val held = Rosters.verifyFirst(cases.held, family, cases.held.by, cases.signPub)
        assertEquals(vectors.keys.devices.map { it.id }, held.devices.map { it.id })
        for (case in cases.next) {
            if (case.valid) {
                assertTrue(case.name, Rosters.verifyNext(held, case.roster).version > held.version)
            } else {
                assertRefused(case.name) { Rosters.verifyNext(held, case.roster) }
            }
        }
    }

    @Test
    fun `following a chain of rosters ends in the same place`() {
        val signPubs = vectors.keys.devices.associate { it.id to it.signPub }
        assertTrue(vectors.roster.chains.isNotEmpty())
        for (chain in vectors.roster.chains) {
            val held = Rosters.verifyFirst(chain.held, family, chain.held.by, signPubs.getValue(chain.held.by))
            val followed = Rosters.follow(held, chain.held, chain.steps)
            assertEquals(chain.name, chain.valid, followed.complete)
            assertEquals(chain.name, chain.endsAt, followed.roster.version)
            if (followed.roster.version > held.version) assertTrue(chain.name, followed.signed in chain.steps)
        }
    }

    @Test
    fun `join proof matches`() = with(vectors.join) {
        val secret = bytes(joinSecret)
        assertEquals(message, JoinMac.message(family, joinId, device, signPub))
        assertEquals(mac, JoinMac.compute(secret, family, joinId, device, signPub))
        assertTrue(JoinMac.verify(mac, secret, family, joinId, device, signPub))
        for (bad in vectors.negative.joinMacs) {
            assertFalse(bad.name, JoinMac.verify(bad.value, secret, family, joinId, device, signPub))
        }
    }

    @Test
    fun `name opens`() = with(vectors.name) {
        assertEquals("homeward-name-v1\n$family\n$device", aad)
        val listed = RosterDevice(device, Role.CHILD, vectors.keys.devices.first { it.id == device }.signPub, nameNonce, nameCt)
        assertEquals(plaintext, DeviceName.open(listed, family, bytes(vectors.keys.familyKey)))
    }

    @Test
    fun `media frame matches both ways`() = with(vectors.media) {
        val parents = ParentsKey(parentsPub, P256.decodePrivate(bytes(vectors.keys.parentsPriv)))
        val childPub = P256.decodePublic(signPub)
        val info = MediaSegmentInfo(family, device, sosId, checkNotNull(MediaTrack.of(track)), seq, startedAt)
        val epk = B64u.encode(bytes(frame).copyOfRange(4, 69))
        assertEquals(aad, info.aad(epk))
        assertTrue(signedString.startsWith("$aad\n$nonce\n"))
        assertArrayEquals(bytes(plaintext), MediaFrame.open(info, bytes(frame), parents, childPub))

        val mine = MediaFrame.seal(info, bytes(plaintext), senderFrom(ephemeralPriv, epk), bytes(nonce), signerOf(device))
        assertArrayEquals(bytes(frame).copyOf(81), mine.copyOf(81))
        assertArrayEquals(bytes(plaintext), MediaFrame.open(info, mine, parents, childPub))

        for (bad in vectors.negative.media) {
            assertRefused(bad.name) { MediaFrame.open(info.copy(seq = bad.seq), bytes(bad.frame), parents, childPub) }
        }
    }

    @Test
    fun `pairing code reads and writes`() {
        val code = PairingCode.parse(vectors.pairing.code)
        assertEquals(vectors.keys.parentsPub, code.parentsPub)
        val expected = HomewardJson.parseToJsonElement(vectors.pairing.json) as JsonObject
        val again = bytes(code.encode().removePrefix("homeward:")).decodeToString()
        assertEquals(expected, HomewardJson.parseToJsonElement(again))
    }

    @Test
    fun `altered envelopes do not open`() {
        for (case in vectors.negative.open) {
            assertRefused(case.name) { EnvelopeCrypto.open(case.envelope, keys(case.familyKey, case.parentsPriv)) }
        }
    }

    @Test
    fun `altered envelopes do not verify`() {
        for (case in vectors.negative.verify) {
            assertFalse(case.name, EnvelopeCrypto.verify(case.envelope, P256.decodePublic(case.signPub)))
        }
    }

    @Test
    fun `newlines never reach a signed string`() {
        for (case in vectors.negative.header) {
            assertRefused(case.name) { case.envelope.header() }
            assertRefused(case.name) { case.envelope.validate() }
            assertFalse(case.name, EnvelopeCrypto.verify(case.envelope, parentsPub))
        }
    }

    @Test
    fun `bad points and ids are refused`() {
        vectors.negative.points.forEach { case -> assertRefused(case.name) { P256.decodePublic(case.value) } }
        vectors.negative.ids.forEach { assertFalse(it.name, Ids.isValid(it.value)) }
    }
}
