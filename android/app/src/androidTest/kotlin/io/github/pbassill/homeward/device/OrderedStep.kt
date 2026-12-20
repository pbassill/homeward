package io.github.pbassill.homeward.device

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import io.github.pbassill.homeward.core.encoding.HomewardJson
import io.github.pbassill.homeward.core.protocol.Envelope
import kotlinx.coroutines.delay
import java.io.File

/**
 * One step of a longer story, which `emulator/run.py` tells in order: between the steps it kills the app, restarts
 * the phone, and watches from outside. An ordinary test run leaves these out.
 *
 * Android is kinder to an app under test. It may start services, and use the camera and the microphone, from the
 * background. So no step may claim that something works in the background. Each prepares, or looks at what the app did
 * while it ran by itself.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class OrderedStep

/** Homeward, as Android sees it. Its classes are the real ones, in their real process. */
internal val app: Context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

internal fun argument(name: String): String =
    checkNotNull(InstrumentationRegistry.getArguments().getString(name)) { "run.py must give -e $name" }

/** What a step hands to run.py, which reads it with run-as, or to a later step. */
internal object Handover {
    private val dir get() = File(app.filesDir, "emulator").apply { mkdirs() }

    fun put(name: String, text: String) = File(dir, name).writeText(text)

    /** An envelope for run.py to post while the app runs by itself. */
    fun put(name: String, envelope: Envelope) = put(name, HomewardJson.encodeToString(Envelope.serializer(), envelope))

    fun get(name: String): String = File(dir, name).readText()
}

internal suspend fun waitUntil(seconds: Int, what: () -> String, condition: suspend () -> Boolean) {
    val deadline = System.nanoTime() + seconds * 1_000_000_000L
    while (!condition()) {
        if (System.nanoTime() > deadline) throw AssertionError("gave up after $seconds s: ${what()}")
        delay(200)
    }
}
