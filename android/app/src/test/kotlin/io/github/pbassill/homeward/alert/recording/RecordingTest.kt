package io.github.pbassill.homeward.alert.recording

import io.github.pbassill.homeward.alert.loc
import io.github.pbassill.homeward.alert.pass
import io.github.pbassill.homeward.contract.Alert
import io.github.pbassill.homeward.contract.LinkException
import io.github.pbassill.homeward.contract.MediaDownload
import io.github.pbassill.homeward.contract.MediaItem
import io.github.pbassill.homeward.contract.fakes.FakeClock
import io.github.pbassill.homeward.contract.fakes.FakeMediaDownload
import io.github.pbassill.homeward.core.protocol.MediaTrack
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

private const val SOS = "sos"
private const val CHILD = "child"

/** Plays at the speed of [clock]. Segments last ten seconds. */
private class FakeDeck(private val clock: FakeClock) : Deck {
    private val queue = mutableListOf<MediaItem>()
    private var began = 0L
    val played = mutableListOf<MediaItem>()
    override var skipped = 0

    private fun settle() {
        while (queue.isNotEmpty() && time - began >= LENGTH) {
            queue.removeAt(0)
            began += LENGTH
            queue.firstOrNull()?.let(played::add)
        }
    }

    /** As during a call: it stands still where it is. */
    override var silenced = false
        set(value) {
            if (value) stoodAt = clock.elapsed() else if (field) began += clock.elapsed() - stoodAt
            field = value
        }
    private var stoodAt = 0L
    var tries = 0

    override fun tryAgain() {
        tries++
    }

    private val time get() = if (silenced) stoodAt else clock.elapsed()

    override val playing: Deck.Playing? get() = settle().let { queue.firstOrNull()?.let { Deck.Playing(it, time - began) } }
    override val left: Int get() = settle().let { queue.size }

    override fun add(item: MediaItem, bytes: ByteArray) {
        if (left == 0) return playNow(item, bytes, 0)
        queue += item
    }

    override fun playNow(item: MediaItem, bytes: ByteArray, position: Long) {
        queue.clear()
        queue += item
        played += item
        began = clock.elapsed() - position
    }

    override fun seek(position: Long) {
        began = clock.elapsed() - position
    }

    override fun setPaused(paused: Boolean) = Unit

    override fun clear() = queue.clear()

    override fun release() = Unit

    private companion object {
        const val LENGTH = 10_000L
    }
}

class RecordingTest {
    private val clock = FakeClock()
    private val media = FakeMediaDownload()
    private val sound = FakeDeck(clock)
    private val picture = FakeDeck(clock)
    private var index = 0L

    private fun item(track: MediaTrack, seq: Int, startedAt: Long = seq * 10_000L, device: String = CHILD) =
        MediaItem(++index, SOS, device, track, seq, startedAt, 4)

    private fun audio(seq: Int, startedAt: Long = seq * 10_000L) = item(MediaTrack.AUDIO, seq, startedAt)

    private fun video(seq: Int, startedAt: Long = seq * 10_000L) = item(MediaTrack.AV, seq, startedAt)

    private fun arrive(vararg items: MediaItem) = items.forEach { media.contents[it] = byteArrayOf(1, 2, 3, 4) }

    private fun TestScope.player(from: MediaDownload = media) =
        RecordingPlayer(SOS, CHILD, from, clock, sound, picture, backgroundScope).also { it.start { true } }

    private val FakeDeck.numbers get() = played.map { it.seq }

    @Test
    fun `order comes from when a part was recorded and not when it arrived`() {
        val timeline = Timeline(listOf(audio(2), audio(0), video(1), audio(1)))
        assertEquals(listOf(0, 1, 2), timeline.sound.map { it.seq })
        assertTrue(timeline.sound.all { it.track == MediaTrack.AUDIO })
        assertEquals(1, timeline.missing)
    }

    @Test
    fun `the video's sound fills holes in the sound`() {
        val timeline = Timeline(listOf(audio(0), audio(2), video(0), video(1), video(2)))
        assertEquals(listOf(MediaTrack.AUDIO, MediaTrack.AV, MediaTrack.AUDIO), timeline.sound.map { it.track })
    }

    @Test
    fun `a picture is shown only for the moment it was taken`() {
        val timeline = Timeline(listOf(video(0), video(3)))
        assertEquals(0, timeline.pictureAt(5_000)?.seq)
        assertNull(timeline.pictureAt(20_000))
        assertEquals(3, timeline.pictureAt(34_000)?.seq)
    }

    @Test
    fun `a clock that was put back does not end the recording`() {
        val (before, after) = audio(5, 1_000_000) to audio(6, 400_000)
        assertEquals(after, Timeline(listOf(before, after)).soundAfter(before))
    }

    @Test
    fun `during a call the picture goes on without the sound, and catches up afterwards`() = runTest {
        arrive(audio(0), video(0), audio(1), video(1))
        val player = player()
        pass(clock, 1_000)
        player.playNewest()
        pass(clock, 2_000)
        assertFalse(player.state.value.silenced)
        val heard = checkNotNull(player.state.value.moment)

        sound.silenced = true
        pass(clock, 5_000)
        assertTrue(player.state.value.silenced)
        assertEquals("the picture's own clock", (heard + 5_000).toDouble(), player.state.value.moment!!.toDouble(), 600.0)
        assertTrue(sound.tries > 0)
        arrive(audio(2), video(2), audio(3), video(3), audio(4), video(4))
        pass(clock, 8_000)
        assertEquals("it has gone on to the next file", 2, picture.numbers.last())

        sound.silenced = false
        pass(clock, 1_000)
        assertFalse(player.state.value.silenced)
        assertEquals("the sound goes on from the newest, not from where it stopped", 4, sound.numbers.last())
        assertEquals(4, picture.numbers.last())
    }

    @Test
    fun `without sound it waits at the end of the picture, and from the start it goes on where it was`() = runTest {
        arrive(audio(0), video(0), audio(1), video(1), audio(2), video(2))
        val player = player()
        pass(clock, 1_000)
        player.playFromStart()
        pass(clock, 2_000)
        sound.silenced = true
        pass(clock, 60_000)
        assertFalse("nothing says that it is playing", player.state.value.hasPicture)
        assertTrue(player.state.value.moment!! <= 31_000)
        arrive(video(3))
        pass(clock, 4_000)
        assertEquals("it has waited for this one", 3, picture.numbers.last())
        sound.silenced = false
        pass(clock, 1_000)
        assertEquals("nothing is skipped that has not been heard", 0, sound.numbers.last())
        assertEquals(0, picture.numbers.last())
    }

    @Test
    fun `everything plays in order with the picture beside it`() = runTest {
        arrive(audio(0), video(0), audio(1), video(1), audio(2), video(2))
        val player = player()
        pass(clock, 1_000)
        assertFalse(player.state.value.started)
        player.playFromStart()
        pass(clock, 12_000)
        assertTrue(player.state.value.hasPicture)
        assertEquals(12_000.0, player.state.value.moment!!.toDouble(), 600.0)
        pass(clock, 25_000)
        assertEquals(listOf(0, 1, 2), sound.numbers)
        assertEquals(listOf(0, 1, 2), picture.numbers)
        assertNull(player.state.value.moment)
    }

    @Test
    fun `a missing part is skipped and the rest still plays`() = runTest {
        arrive(audio(0), audio(1), audio(3), video(3))
        val player = player()
        pass(clock, 1_000)
        player.playFromStart()
        pass(clock, 40_000)
        assertEquals(listOf(0, 1, 3), sound.numbers)
        assertEquals(listOf(3), picture.numbers)
        assertEquals(4, player.state.value.missing)
    }

    @Test
    fun `sound alone and picture alone both play`() = runTest {
        arrive(audio(0), audio(1))
        val player = player()
        pass(clock, 1_000)
        player.playFromStart()
        pass(clock, 15_000)
        assertEquals(listOf(0, 1), sound.numbers)
        assertFalse(player.state.value.hasPicture)

        media.contents.clear()
        arrive(video(2), video(3))
        pass(clock, 20_000)
        assertEquals(listOf(MediaTrack.AV, MediaTrack.AV), sound.played.drop(2).map { it.track })
        assertEquals(listOf(2, 3), picture.numbers)
    }

    @Test
    fun `live play begins at the newest and goes on as more comes`() = runTest {
        arrive(audio(0), audio(1), audio(2))
        val player = player()
        pass(clock, 1_000)
        player.playNewest()
        pass(clock, 11_000)
        assertEquals(listOf(2), sound.numbers)
        arrive(audio(3))
        pass(clock, 5_000)
        assertEquals(listOf(2, 3), sound.numbers)
        assertNotNull(player.state.value.moment)
    }

    @Test
    fun `a part that cannot be opened is counted and passed over`() = runTest {
        val bad = audio(1)
        arrive(audio(0), bad, audio(2))
        val player = player(object : MediaDownload by media {
            override suspend fun open(item: MediaItem) =
                if (item == bad) throw LinkException(LinkException.Reason.DAMAGED) else media.open(item)
        })
        pass(clock, 1_000)
        player.playFromStart()
        pass(clock, 25_000)
        assertEquals(listOf(0, 2), sound.numbers)
        assertEquals(1, player.state.value.unplayable)
    }

    @Test
    fun `losing the relay pauses the recording and does not lose it`() = runTest {
        arrive(audio(0))
        media.failure = LinkException.Reason.OFFLINE
        val player = player()
        pass(clock, 5_000)
        assertEquals(LinkException.Reason.OFFLINE, player.state.value.trouble)
        player.playNewest()
        media.failure = null
        pass(clock, 8_000)
        assertNull(player.state.value.trouble)
        assertEquals(listOf(0), sound.numbers)
    }

    @Test
    fun `another phone's recording of the same id is left out`() = runTest {
        arrive(audio(0), item(MediaTrack.AUDIO, 1, device = "other"))
        val player = player()
        pass(clock, 1_000)
        assertEquals(1, player.state.value.arrived)
    }

    @Test
    fun `a saved copy holds everything and lists what is missing`() = runTest {
        val bad = video(1)
        arrive(audio(0, 1_760_000_000_000), bad, item(MediaTrack.PHOTO, 0))
        val source = object : MediaDownload by media {
            override suspend fun open(item: MediaItem) =
                if (item == bad) throw LinkException(LinkException.Reason.DAMAGED) else media.open(item)
        }
        val alert = Alert(SOS, CHILD, 1_760_000_000_000, 1_760_000_000_000, locations = listOf(loc(1_760_000_000_000).copy(src = "=cmd,x")))
        val out = ByteArrayOutputStream()
        val report = EvidenceExport(source).write(SOS, CHILD, alert, out) { _, _ -> }
        assertEquals(ExportReport(2, 1), report)

        val files = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            while (true) files[(zip.nextEntry ?: break).name] = zip.readBytes()
        }
        assertEquals(
            setOf("sound-00000-20251009T085320Z.m4a", "photo-00000-19700101T000000Z.jpg", "recordings.csv", "places.csv", "summary.txt"),
            files.keys,
        )
        val hash = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 2, 3, 4)).joinToString("") { "%02x".format(it) }
        assertTrue(files.getValue("recordings.csv").decodeToString().contains("sound-00000-20251009T085320Z.m4a,2025-10-09T08:53:20Z,4,$hash"))
        assertTrue(files.getValue("places.csv").decodeToString().endsWith("2025-10-09T08:53:20Z,51.5074,-0.1278,12.0,cmdx,64\n"))
        assertTrue(files.getValue("summary.txt").decodeToString().contains("could not be saved: 1"))
        assertTrue(files.getValue("summary.txt").decodeToString().contains("video-00001"))
    }
}
