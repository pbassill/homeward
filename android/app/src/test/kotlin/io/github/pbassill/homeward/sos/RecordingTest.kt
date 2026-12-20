@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.pbassill.homeward.sos

import io.github.pbassill.homeward.contract.ActiveSos
import io.github.pbassill.homeward.contract.fakes.FakeMediaUpload
import io.github.pbassill.homeward.contract.fakes.FakeProblems
import io.github.pbassill.homeward.contract.fakes.FakeSosState
import io.github.pbassill.homeward.core.protocol.MediaTrack
import io.github.pbassill.homeward.core.protocol.StatusProblem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RecordingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val state = FakeSosState().apply { begin(ActiveSos("a", START, drill = false)) }
    private val upload = FakeMediaUpload()
    private val problems = FakeProblems()
    private val session = SosSession(SosRef("a", START, drill = false))
    private val dir by lazy { File(folder.root, "plain") }
    private var outcome: Throwable? = null

    private fun TestScope.keeper() = SegmentKeeper(dir, state, upload, backgroundScope, StandardTestDispatcher(testScheduler))

    private fun plainFiles() = dir.listFiles().orEmpty().toList()

    private fun TestScope.record(part: SosPart, working: () -> Unit = {}): Job = backgroundScope.launch {
        try {
            part.run(session, working)
        } catch (e: IllegalStateException) {
            outcome = e
        } catch (e: IOException) {
            outcome = e
        }
    }

    private fun TestScope.pass(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    // Sound

    private class FakeSound : SoundSource {
        var made = 0
        var failAt = Int.MAX_VALUE
        var quietFrom = Int.MAX_VALUE
        var fullDisk = false
        var closed = false
        override var silenced = false

        override suspend fun read(): AacFrame? {
            delay(100)
            if (made >= failAt) error("unplugged")
            if (made >= quietFrom) return null
            return AacFrame(byteArrayOf((made % 100).toByte()), made++ * 100_000L)
        }

        override fun file(target: File) = object : SoundFile {
            val bytes = mutableListOf<Byte>()

            override fun write(frame: AacFrame) {
                if (fullDisk) throw IOException("no space left")
                bytes += frame.bytes.toList()
            }

            override fun finish() = target.writeBytes(bytes.toByteArray())
            override fun abandon() = Unit
        }

        override fun close() {
            closed = true
        }
    }

    private fun TestScope.audio(sound: FakeSound) =
        AudioPart({ sound }, keeper(), VirtualClock(testScheduler), problems, StandardTestDispatcher(testScheduler))

    @Test
    fun `sound is cut into ten second files without losing a frame, and no plain file stays`() = runTest {
        val sound = FakeSound()
        val job = record(audio(sound))
        pass(35_000)
        assertEquals(listOf(0, 1, 2), upload.segments.map { it.seq })
        assertTrue(upload.segments.all { it.track == MediaTrack.AUDIO && it.plain.size == 100 })
        assertEquals(10_000L, upload.segments[1].startedAt - upload.segments[0].startedAt)
        assertEquals("only the one being recorded", 0, plainFiles().size)
        job.cancelAndJoin()
        runCurrent()
        assertEquals("the last part is kept too", sound.made, upload.segments.sumOf { it.plain.size })
        assertTrue(sound.closed)
        assertEquals(emptyList<File>(), plainFiles())
    }

    @Test
    fun `sound that breaks off keeps what there is`() = runTest {
        val sound = FakeSound().apply { failAt = 42 }
        record(audio(sound))
        pass(10_000)
        assertEquals("unplugged", outcome?.message)
        assertEquals(42, upload.segments.single().plain.size)
        assertTrue(sound.closed)
    }

    @Test
    fun `a microphone that gives nothing is a failure, and one that is silenced is reported`() = runTest {
        record(audio(FakeSound().apply { quietFrom = 5 }))
        pass(10_000)
        assertEquals("the microphone gives nothing", outcome?.message)
        record(audio(FakeSound().apply { silenced = true }))
        pass(11_000)
        assertTrue(StatusProblem.SOS_AUDIO_FAILED in problems.current.value)
    }

    @Test
    fun `a full disk fails cleanly`() = runTest {
        val sound = FakeSound().apply { fullDisk = true }
        record(audio(sound))
        pass(1_000)
        assertTrue(outcome is IOException)
        assertTrue(sound.closed)
        assertEquals(emptyList<File>(), plainFiles())
    }

    // Numbers and files

    @Test
    fun `the next number is saved before anything is recorded, and goes on after a restart`() = runTest {
        val first = keeper().next("a", MediaTrack.AV)
        assertEquals(0, first.seq)
        assertEquals(mapOf("av" to 1), state.active.value?.nextSeq)
        assertEquals(1, keeper().next("a", MediaTrack.AV).seq)
        assertEquals(0, keeper().next("a", MediaTrack.AUDIO).seq)
        assertThrows(IllegalStateException::class.java) { keeper().next("over", MediaTrack.AV) }
    }

    @Test
    fun `a segment there is no room for is lost, and its plain file with it`() = runTest {
        upload.hasRoom = false
        val draft = keeper().next("a", MediaTrack.AUDIO)
        draft.file.writeText("plain")
        keeper().keep(draft, START)
        runCurrent()
        assertEquals(emptyList<File>(), plainFiles())
    }

    @Test
    fun `what a crash left behind is deleted at the next start`() = runTest {
        dir.mkdirs()
        File(dir, "av-7.mp4").writeText("half a video")
        keeper().purge()
        assertEquals(emptyList<File>(), plainFiles())
    }

    // Video

    private inner class FakeCamera(val scope: TestScope) : VideoCamera {
        var takes = 0
        var begins = true
        var breaksAfter: Long? = null
        var closed = false

        /** It says that it records, and then there is nothing in the file. */
        var empty = false

        override suspend fun record(target: File): VideoTake {
            val number = takes++
            val done = CompletableDeferred<Boolean>()
            fun finish() {
                if (!done.isCompleted && !empty) target.writeText("take $number")
                done.complete(!empty)
            }
            breaksAfter?.let { scope.backgroundScope.launch { delay(it).also { finish() } } }
            return object : VideoTake {
                override suspend fun begun(): Boolean {
                    delay(if (begins) 200 else Long.MAX_VALUE)
                    return true
                }

                override fun stop() {
                    scope.backgroundScope.launch { delay(300).also { finish() } }
                }

                override suspend fun finished() = done.await()
            }
        }

        override suspend fun close() {
            closed = true
        }
    }

    private fun TestScope.video(camera: FakeCamera) = VideoPart({ camera }, keeper(), VirtualClock(testScheduler))

    @Test
    fun `video is cut into files, and the last one is finished before the camera closes`() = runTest {
        val camera = FakeCamera(this)
        var worked = 0
        val job = record(video(camera)) { worked++ }
        pass(25_000)
        assertEquals(listOf("take 0", "take 1"), upload.segments.map { it.plain.decodeToString() })
        assertEquals("after each file that has something in it", 2, worked)
        job.cancelAndJoin()
        runCurrent()
        assertTrue(camera.closed)
        assertArrayEquals("take 2".toByteArray(), upload.segments.last().plain)
        assertEquals(emptyList<File>(), plainFiles())
    }

    @Test
    fun `a camera that begins but gives no pictures is a failure, and never counts as working`() = runTest {
        val camera = FakeCamera(this).apply { empty = true }
        var worked = 0
        record(video(camera)) { worked++ }
        pass(15_000)
        assertEquals("the camera gives no pictures", outcome?.message)
        assertEquals(0, worked)
        assertTrue(camera.closed)
        assertEquals(emptyList<File>(), plainFiles())
    }

    @Test
    fun `a camera that is taken away keeps what it had, fails, and lets go`() = runTest {
        val camera = FakeCamera(this).apply { breaksAfter = 4_000 }
        record(video(camera))
        pass(6_000)
        assertEquals("the camera stopped recording", outcome?.message)
        assertEquals("take 0", upload.segments.single().plain.decodeToString())
        assertTrue(camera.closed)
    }

    @Test
    fun `a camera that never begins, or never opens, is a failure`() = runTest {
        val camera = FakeCamera(this).apply { begins = false }
        record(video(camera))
        pass(20_000)
        assertEquals("the camera did not start recording", outcome?.message)
        assertTrue(camera.closed)
        record(VideoPart({ CompletableDeferred<VideoCamera>().await() }, keeper(), VirtualClock(testScheduler)))
        pass(16_000)
        assertEquals("the camera did not open", outcome?.message)
        assertFalse(plainFiles().any())
    }
}
