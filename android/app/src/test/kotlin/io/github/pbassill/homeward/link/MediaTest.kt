package io.github.pbassill.homeward.link

import io.github.pbassill.homeward.SoftwareVault
import io.github.pbassill.homeward.TestFamily
import io.github.pbassill.homeward.TestPhone
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.core.encoding.Ids
import io.github.pbassill.homeward.core.protocol.MediaSegmentInfo
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.StatusProblem
import io.github.pbassill.homeward.store.FamilyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val family = TestFamily()
    private val relay = FakeRelay().start()
    private val clock = FakeClock()
    private val problems = FakeProblems()
    private val sosId = Ids.random()
    private val plain = ByteArray(5_000) { it.toByte() }

    @Before
    fun setUp() {
        relay.roster = family.signed()
    }

    @After
    fun tearDown() {
        scope.cancel()
        relay.close()
    }

    private fun connection(phone: TestPhone): Connection {
        val api = RelayApi(relay.url)
        return Connection(api, Sessions(api, family.id, phone.id, phone.vault.signer, clock))
    }

    private suspend fun uploader(files: SegmentFiles, vault: SoftwareVault = SoftwareVault()): MediaUploader {
        val store: FamilyStore = family.store(family.child1, scope)
        val connection = connection(family.child1)
        return MediaUploader(store, files, family.child1.vault.signer, vault, problems, clock) { connection }
    }

    private fun item(track: MediaTrack, seq: Int, startedAt: Long) =
        MediaItem(1, sosId, family.child1.id, track, seq, startedAt, 0)

    private suspend fun reader(): MediaReader {
        val connection = connection(family.parent1)
        return MediaReader(family.store(family.parent1, scope)) { connection }
    }

    @Test
    fun `a segment reaches a parent and then leaves the phone`() = runBlocking {
        val files = SegmentFiles(folder.newFolder())
        val uploader = uploader(files)
        assertTrue(uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain))
        assertEquals(1, uploader.backlog.value.segments)
        scope.launch { uploader.run() }
        waitUntil("uploaded") { uploader.backlog.value.segments == 0 }
        assertArrayEquals(plain, reader().open(item(MediaTrack.AUDIO, 0, 7)))
        assertEquals(0, files.oldestFirst().size)
    }

    @Test
    fun `nothing readable is left on disk`() = runBlocking {
        val dir = folder.newFolder()
        val marker = "a sound nobody else may hear".toByteArray()
        uploader(SegmentFiles(dir)).submit(sosId, MediaTrack.AUDIO, 0, 7, marker)
        val saved = dir.listFiles().orEmpty()
        assertTrue(saved.isNotEmpty())
        assertTrue(saved.none { String(marker, Charsets.ISO_8859_1) in it.readText(Charsets.ISO_8859_1) })
    }

    @Test
    fun `keeps a segment through failures and sends it in the end`() = runBlocking {
        val answers = ArrayDeque(listOf(507, 503))
        relay.interfere = { if (it.method == "PUT") synchronized(answers) { answers.removeFirstOrNull() }?.let { code -> MockResponse(code = code) } else null }
        val uploader = uploader(SegmentFiles(folder.newFolder()))
        uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain)
        scope.launch { uploader.run() }
        waitUntil("uploaded") { uploader.backlog.value.segments == 0 }
        assertEquals(1, relay.media.size)
    }

    @Test
    fun `a used number does not lose the recording`() = runBlocking {
        relay.media["$sosId/${family.child1.id}/audio/0"] = byteArrayOf(1)
        val uploader = uploader(SegmentFiles(folder.newFolder()))
        uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain)
        scope.launch { uploader.run() }
        waitUntil("uploaded under another number") { relay.media.size == 2 && uploader.backlog.value.segments == 0 }
        assertArrayEquals(plain, reader().open(item(MediaTrack.AUDIO, 1_000_000, 7)))
    }

    @Test
    fun `refuses a recording that the child did not sign`() = runBlocking {
        val uploader = uploader(SegmentFiles(folder.newFolder()))
        uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain)
        scope.launch { uploader.run() }
        waitUntil("uploaded") { relay.media.size == 1 }
        // The same frame under another time is not what the child signed.
        val failure = runCatching { reader().open(item(MediaTrack.AUDIO, 0, 8)) }.exceptionOrNull() as LinkException
        assertEquals(LinkException.Reason.DAMAGED, failure.reason)
        val missing = runCatching { reader().open(item(MediaTrack.AUDIO, 5, 7)) }.exceptionOrNull() as LinkException
        assertEquals(LinkException.Reason.REFUSED, missing.reason)
    }

    @Test
    fun `when room runs out the oldest video goes first and then sound`() {
        val files = SegmentFiles(folder.newFolder(), maxBytes = 300)
        fun save(track: MediaTrack, seq: Int) =
            files.save(MediaSegmentInfo(family.id, family.child1.id, sosId, track, seq, seq.toLong()), ByteArray(100), ByteArray(1))
        assertTrue(save(MediaTrack.AUDIO, 0))
        assertTrue(save(MediaTrack.AV, 1))
        assertTrue(save(MediaTrack.AV, 2))
        assertTrue(save(MediaTrack.AUDIO, 3))
        assertEquals(listOf(0, 2, 3), files.oldestFirst().map { it.info.seq })
        assertTrue(save(MediaTrack.AUDIO, 4))
        assertTrue(save(MediaTrack.AUDIO, 5))
        assertEquals(listOf(3, 4, 5), files.oldestFirst().map { it.info.seq })
        assertEquals(3, files.dropped)
    }

    private fun SegmentFiles.put(track: MediaTrack, seq: Int, bytes: Int = 100) =
        save(MediaSegmentInfo(family.id, family.child1.id, sosId, track, seq, seq.toLong()), ByteArray(bytes), ByteArray(1))

    @Test
    fun `a phone that stays full keeps what is waiting, and still saves what it can`() {
        // Another app takes whatever room there is, so deleting gains nothing. Each write still works.
        val files = SegmentFiles(folder.newFolder(), freeBytes = { 1_000_000 })
        for (seq in 0..4) assertTrue(files.put(MediaTrack.AUDIO, seq))
        for (seq in 5..9) assertTrue(files.put(MediaTrack.AV, seq))
        assertEquals((0..9).toList(), files.oldestFirst().map { it.info.seq })
        assertEquals(0, files.dropped)
    }

    @Test
    fun `sound is never deleted to make room for video`() {
        val files = SegmentFiles(folder.newFolder(), maxBytes = 300)
        for (seq in 0..2) assertTrue(files.put(MediaTrack.AUDIO, seq))
        assertFalse(files.put(MediaTrack.AV, 3))
        assertEquals(listOf(0, 1, 2), files.oldestFirst().map { it.info.seq })
    }

    @Test
    fun `says so when a recording could not be written`() = runBlocking {
        val dir = folder.newFolder()
        val uploader = uploader(SegmentFiles(dir))
        assertTrue(dir.deleteRecursively())
        assertFalse(uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain))
        assertTrue(StatusProblem.STORAGE_LOW in problems.current.value)
        assertEquals(1, uploader.backlog.value.dropped)
    }

    @Test
    fun `a Keystore that fails for a moment does not lose a recording`() = runBlocking {
        val vault = family.child1.vault
        val uploader = uploader(SegmentFiles(folder.newFolder()), vault)
        vault.broken = true
        scope.launch {
            delay(500)
            vault.broken = false
        }
        assertTrue(uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain))
        assertEquals(emptySet<StatusProblem>(), problems.current.value)
        scope.launch { uploader.run() }
        waitUntil("uploaded") { relay.media.size == 1 }
        assertArrayEquals(plain, reader().open(item(MediaTrack.AUDIO, 0, 7)))
    }

    @Test
    fun `a recording is kept even if its key cannot be put away`() = runBlocking {
        // That key is only for sealing it again under another number, which is hardly ever needed.
        val uploader = uploader(SegmentFiles(folder.newFolder()), SoftwareVault().apply { broken = true })
        assertTrue(uploader.submit(sosId, MediaTrack.AUDIO, 0, 7, plain))
        scope.launch { uploader.run() }
        waitUntil("uploaded") { relay.media.size == 1 }
    }

    @Test
    fun `a relay with no room for video still gets the sound, and video is not sent again and again`() = runBlocking {
        relay.interfere = { if (it.method == "PUT" && "/av/" in it.url.encodedPath) MockResponse(code = 507) else null }
        val uploader = uploader(SegmentFiles(folder.newFolder()))
        for (seq in 0..4) uploader.submit(sosId, MediaTrack.AV, seq, seq.toLong(), plain)
        scope.launch { uploader.run() }
        for (seq in 0..4) uploader.submit(sosId, MediaTrack.AUDIO, seq, seq.toLong(), plain)
        waitUntil("the sound is there") { relay.media.size == 5 }
        delay(3_000)
        fun tries() = relay.requests.toList().count { it.startsWith("PUT media") && "/av/" in it }
        assertEquals("one try, and then nothing for some minutes", 1, tries())
        assertTrue(StatusProblem.RELAY_STORAGE_FULL in problems.current.value)

        relay.interfere = { null }
        clock.advance(6 * 60_000)
        uploader.nudge()
        waitUntil("the video follows") { relay.media.size == 10 }
        waitUntil("the problem is over") { problems.current.value.isEmpty() }
    }

    @Test
    fun `one video that never gets through does not hold up the newer ones`() = runBlocking {
        relay.interfere = { if (it.method == "PUT" && it.url.encodedPath.endsWith("/av/0")) MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() else null }
        val uploader = uploader(SegmentFiles(folder.newFolder()))
        for (seq in 0..3) uploader.submit(sosId, MediaTrack.AV, seq, seq.toLong(), plain)
        scope.launch { uploader.run() }
        waitUntil("the others are there") { relay.media.size == 3 }
        val sent = relay.requests.toList().filter { it.startsWith("PUT media") }.map { it.substringAfterLast('/') }.distinct()
        assertEquals("the newest comes after it", listOf("0", "3"), sent.take(2))
        relay.interfere = { null }
        waitUntil("and it is tried again by itself") { relay.media.size == 4 }
    }
}
