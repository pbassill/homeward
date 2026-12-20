package io.github.pbassill.homeward.sos

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One SOS, as its parts share it while the process lives.
 *
 * @property resumed it began before this process did, so the child's hold of the button is not on the screen.
 */
class SosSession(val sos: SosRef, val resumed: Boolean = false) {
    val sosId get() = sos.sosId

    /** The envelope of the alert, so that a part that starts again does not send a second one. */
    @Volatile
    var startEnvelope: String? = null

    /** Whether the relay has the alert. */
    val accepted = MutableStateFlow(false)
}

/**
 * Something that runs for as long as an SOS does. Throw, or return, when it stops working: the engine
 * reports that and starts it again. Give back the hardware when cancelled.
 */
fun interface SosPart {
    /** Call [working] when it is known to work. It may be called often. */
    suspend fun run(session: SosSession, working: () -> Unit)
}

/** What the engine needs from the phone itself. */
interface SosPhone {
    /** Locks, with the display off. */
    fun displayOff()

    fun stayAwake()

    /** Calls [onChange] at once if possible, and at each change. */
    fun watchStrain(onChange: (Strain) -> Unit)

    /** Undoes [stayAwake] and [watchStrain]. */
    fun release()
}

/**
 * Waits for the service before opening the camera or the microphone in an SOS that has been resumed. Without it
 * Android hands out silence, or no camera, and the first minutes after a restart would be lost. It does not wait
 * for long: if the service never comes, trying is better than nothing.
 */
class AfterService(private val types: () -> StateFlow<Int>, private val needed: Int, private val part: SosPart) : SosPart {
    override suspend fun run(session: SosSession, working: () -> Unit) {
        if (session.resumed) withTimeoutOrNull(WAIT_MILLIS) { types().first { it and needed != 0 } }
        part.run(session, working)
    }

    private companion object {
        const val WAIT_MILLIS = 5_000L
    }
}
