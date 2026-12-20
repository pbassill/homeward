package io.github.pbassill.homeward.core.protocol

import io.github.pbassill.homeward.core.assertRefused
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.B64u
import io.github.pbassill.homeward.core.encoding.Ids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
    private val family = TestFamily()
    private val child = PairingCode(
        v = 1,
        relay = "https://relay.example.org",
        family = family.id,
        joinId = Ids.random(),
        joinSecret = B64u.encode(randomBytes(32)),
        issuer = family.parent1.id,
        issuerPub = family.parent1.signPub,
        role = Role.CHILD,
        familyKey = B64u.encode(family.familyKey),
        parentsPub = B64u.encode(P256.encodePublic(family.parentsPair.public)),
        expiresAt = 1_000,
    )
    private val parent = child.copy(role = Role.PARENT, parentsPriv = B64u.encode(P256.encodePrivate(family.parentsPair.private)))

    @Test
    fun `round trips for both roles`() {
        assertEquals(child, PairingCode.parse(child.encode()))
        assertEquals(parent, PairingCode.parse(parent.encode()))
        assertFalse("parentsPriv" in checkNotNull(B64u.decode(child.encode().removePrefix("homeward:"))).decodeToString())
    }

    @Test
    fun `the parents' private key goes to parents and nobody else`() {
        assertRefused("child with it") { PairingCode.parse(parent.copy(role = Role.CHILD).encode()) }
        assertRefused("parent without it") { PairingCode.parse(parent.copy(parentsPriv = null).encode()) }
        val other = B64u.encode(P256.encodePrivate(P256.generate().private))
        assertRefused("mismatched pair") { PairingCode.parse(parent.copy(parentsPriv = other).encode()) }
    }

    @Test
    fun `broken codes are refused`() {
        assertRefused("another QR code") { PairingCode.parse("https://example.org") }
        assertRefused("cut short") { PairingCode.parse(child.encode().dropLast(9)) }
        assertRefused("plain http") { PairingCode.parse(child.copy(relay = "http://relay.example.org").encode()) }
        assertRefused("secret") { PairingCode.parse(child.copy(joinSecret = "AAAA").encode()) }
        assertRefused("version") { PairingCode.parse(child.copy(v = 2).encode()) }
    }

    @Test
    fun `codes run out and never print their secrets`() {
        assertFalse(child.isExpired(999))
        assertTrue(child.isExpired(1_000))
        assertEquals("PairingCode(role=PARENT)", parent.toString())
    }

    @Test
    fun `relay addresses`() {
        assertEquals("https://relay.example.org", RelayUrl.normalise(" HTTPS://Relay.Example.org/ ", false))
        assertEquals("https://relay.example.org:8443/hw", RelayUrl.normalise("https://relay.example.org:8443/hw/", false))
        assertEquals("http://localhost:8080", RelayUrl.normalise("http://localhost:8080", true))
        for (bad in listOf("", "relay.example.org", "http://relay.example.org", "http://localhost", "ftp://x.org", "https://u:p@x.org", "https://x.org/?a=b", "https://", "https://x.org:0")) {
            assertNull(bad, RelayUrl.normalise(bad, false))
        }
        assertNull(RelayUrl.normalise("http://localhost.example.org", true))
    }
}
