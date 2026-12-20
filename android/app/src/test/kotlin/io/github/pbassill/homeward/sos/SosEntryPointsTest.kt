package io.github.pbassill.homeward.sos

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.pbassill.homeward.contract.SosState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Safety rule 1: only the child's own action starts the microphone or camera. This reads the compiled code of
 * the whole app, so it fails when any team's code learns to start [SosService], to begin an SOS, or to record.
 * If it fails, do not add to the lists below: find another way.
 */
class SosEntryPointsTest {
    private val app = ClassReferences.ofApp(SosService::class.java)

    private fun mentioning(vararg types: String) = app.filter { found -> found.mentions.any { it in types } }.owners()

    private fun calling(type: Class<*>, method: String) = app.filter { "${type.name}.$method" in it.calls }.owners()

    private fun List<ClassReferences>.owners() = map { it.owner.removePrefix(PACKAGE) }.toSortedSet()

    @Test
    fun `only the activity and a resume can start the service`() {
        val found = app.filter(::mentionsService).owners() - "sos.SosService"
        assertEquals(sortedSetOf("sos.SosActivity", "sos.SosResume"), found)
    }

    @Test
    fun `an SOS begins only in the service and the activity, and the saved state only in the engine`() {
        assertEquals(sortedSetOf("sos.SosActivity", "sos.SosService"), calling(SosEngine::class.java, "begin"))
        assertEquals(sortedSetOf("sos.SosEngine"), calling(SosState::class.java, "begin"))
        assertEquals("nobody goes round the interface", sortedSetOf<String>(), calling(io.github.pbassill.homeward.store.SosStateFile::class.java, "begin"))
        assertEquals("a resume needs an SOS that is active", sortedSetOf("sos.Sos"), calling(SosResume::class.java, "start"))
    }

    @Test
    fun `only the parts of an SOS can record sound or video`() {
        assertEquals(sortedSetOf("sos.Microphone", "sos.Mp4Sound"), mentioning("android.media.AudioRecord", "android.media.MediaRecorder", "android.media.MediaMuxer"))
        assertEquals(sortedSetOf("sos.BackCamera"), mentioning("androidx.camera.video.Recorder", "androidx.camera.video.VideoCapture"))
        assertEquals(sortedSetOf("sos.SosHardware"), calling(Microphone.Companion::class.java, "open"))
        // A suspending function calls itself when it goes on.
        assertEquals(setOf("sos.SosHardware"), calling(BackCamera.Companion::class.java, "open") - "sos.BackCamera")
        assertEquals("these play a sound", sortedSetOf<String>(), mentioning("android.hardware.Camera", "android.media.MediaActionSound"))
    }

    /** Without this, a scan that finds nothing would look like a safe app. */
    @Test
    fun `the scan sees every way to name the service`() {
        assertTrue("the whole app was read", app.size > 100 && app.any { "AppGraph" in it.name } && app.any { "LinkService" in it.name })
        for (decoy in listOf(ByClass::class.java, ByName::class.java, ByShortName::class.java, ByCompanion::class.java)) {
            val bytes = checkNotNull(decoy.getResourceAsStream("/" + decoy.name.replace('.', '/') + ".class")).readBytes()
            assertTrue("${decoy.simpleName} is caught", mentionsService(ClassReferences.read(bytes)))
        }
    }

    private fun mentionsService(found: ClassReferences) =
        found.mentions.any { it.endsWith("SosService") || "SosService$" in it || it.endsWith("SosService;") }

    @Suppress("unused")
    private class ByClass {
        fun start(context: Context) = context.startService(Intent(context, SosService::class.java))
    }

    @Suppress("unused")
    private class ByName {
        fun start(context: Context) =
            context.startService(Intent().setComponent(ComponentName(context, "io.github.pbassill.homeward.sos.SosService")))
    }

    @Suppress("unused")
    private class ByShortName {
        fun start(context: Context) = context.startService(Intent().setClassName(context, ".sos.SosService"))
    }

    @Suppress("unused")
    private class ByCompanion {
        fun start(activity: SosActivity) = SosService.start(activity, drill = false)
    }

    private companion object {
        const val PACKAGE = "io.github.pbassill.homeward."
    }
}
