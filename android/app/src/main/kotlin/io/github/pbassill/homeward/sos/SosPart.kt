package io.github.pbassill.homeward.sos

import kotlinx.coroutines.flow.MutableStateFlow

/** One SOS, as its parts share it while the process lives. */
class SosSession(val sos: SosRef) {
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
