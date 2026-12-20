package io.github.pbassill.homeward.device

import io.github.pbassill.homeward.contract.graph
import io.github.pbassill.homeward.core.ProtocolException
import io.github.pbassill.homeward.core.crypto.AesGcm
import io.github.pbassill.homeward.core.crypto.ContentKeys
import io.github.pbassill.homeward.core.crypto.P256
import io.github.pbassill.homeward.core.crypto.ParentsKey
import io.github.pbassill.homeward.core.crypto.Signatures
import io.github.pbassill.homeward.core.crypto.randomBytes
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.Address
import io.github.pbassill.homeward.core.protocol.EnvelopeCrypto
import io.github.pbassill.homeward.core.protocol.Header
import io.github.pbassill.homeward.core.protocol.MediaFrame
import io.github.pbassill.homeward.core.protocol.MediaSegmentInfo
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.Retain
import io.github.pbassill.homeward.store.KeystoreVault
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyStore

/** The real Android Keystore, which the tests on a computer do not have. */
class KeystoreTest {
    private val vault = KeystoreVault()
    private val message = "said by this phone".toByteArray()
    private val parents = P256.generate()
    private val plain = randomBytes(200_000)
    private var inNoFamily = false

    /** The app uses the same two keys. Without them, a phone that is in a family could no longer speak in it. */
    @Before
    fun thisPhoneIsInNoFamily() {
        inNoFamily = app.graph.family.info.value == null
        assumeTrue("Homeward needs its keys on this phone", inNoFamily)
    }

    /** Clear the app's data afterwards: what it saved in its private area can no longer be opened. */
    @After
    fun tidyUp() {
        if (inNoFamily) vault.deleteAll()
    }

    @Test
    fun theSigningKeySignsAsTheProtocolSays() {
        val public = P256.decodePublic(vault.createSigningKey())
        // Verifying also checks for strict DER. A signature that only sometimes passed would sometimes lose an SOS.
        repeat(50) {
            val said = message + it.toByte()
            assertTrue("signature $it", Signatures.verify(public, said, vault.signer.sign(said)))
        }
        assertFalse(Signatures.verify(public, message, vault.signer.sign(plain)))
        assertTrue("a new object finds the same key", Signatures.verify(public, message, KeystoreVault().signer.sign(message)))
    }

    @Test
    fun neitherKeyCanBeTakenOut() {
        vault.createSigningKey()
        vault.wrap(message)
        assertEquals(2, names().size)
        for (name in names()) assertNull(name, keyStore().getKey(name, null).encoded)
    }

    @Test
    fun aMessageSealedAndSignedHereOpensForParentsOnly() {
        val public = P256.decodePublic(vault.createSigningKey())
        val header = Header(Ids.random(), Ids.random(), Address.PARENTS, Retain.QUEUE, System.currentTimeMillis())
        val sealed = EnvelopeCrypto.sealToParents(header, message, parents.public, vault.signer)
        assertTrue(EnvelopeCrypto.verify(sealed, public))
        assertArrayEquals(message, EnvelopeCrypto.open(sealed, ContentKeys(null, ParentsKey(parents.public, parents.private))))
        val stranger = P256.generate()
        assertThrows(ProtocolException::class.java) {
            EnvelopeCrypto.open(sealed, ContentKeys(null, ParentsKey(stranger.public, stranger.private)))
        }
        assertFalse("changed on the way", EnvelopeCrypto.verify(sealed.copy(ts = sealed.ts + 1), public))
    }

    @Test
    fun aRecordingSealedAndSignedHereOpensForParentsOnly() {
        val public = P256.decodePublic(vault.createSigningKey())
        val info = MediaSegmentInfo(Ids.random(), Ids.random(), Ids.random(), MediaTrack.AUDIO, 3, System.currentTimeMillis())
        val frame = MediaFrame.sealKeepingKey(info, plain, parents.public, vault.signer).frame
        assertArrayEquals(plain, MediaFrame.open(info, frame, ParentsKey(parents.public, parents.private), public))
        assertThrows("in another's place", ProtocolException::class.java) {
            MediaFrame.open(info.copy(seq = 4), frame, ParentsKey(parents.public, parents.private), public)
        }
    }

    @Test
    fun aWrappedSecretOpensOnlyUnchangedAndOnlyWhileTheKeyExists() {
        val secret = randomBytes(AesGcm.KEY_BYTES)
        val wrapped = vault.wrap(secret)
        assertArrayEquals("for a new object too", secret, KeystoreVault().unwrap(wrapped))
        val changed = wrapped.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertThrows(ProtocolException::class.java) { vault.unwrap(changed) }
        vault.deleteAll()
        assertTrue(names().isEmpty())
        assertThrows(Exception::class.java) { vault.unwrap(wrapped) }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun names() = keyStore().aliases().toList().filter { it.startsWith("homeward-") }
}
