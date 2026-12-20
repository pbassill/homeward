package io.github.pbassill.homeward.sos

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sees to it that `SosService` is in the foreground. It is already, unless the process was restarted or
 * Android refused. If Android allowed only some of the [wanted] types, it asks again now and then.
 */
class ServicePart(
    private val types: () -> StateFlow<Int>,
    private val wanted: Int,
    private val resumeService: () -> Unit,
) : SosPart {
    override suspend fun run(session: SosSession, working: () -> Unit) {
        val types = types()
        // The activity may have started it a moment ago.
        withTimeoutOrNull(STARTING_MILLIS) { types.first { it != 0 } }
        while (true) {
            if (types.value != wanted) {
                resumeService()
                withTimeoutOrNull(STARTING_MILLIS) { types.first { it != 0 } } ?: error("the SOS service did not start")
            }
            working()
            withTimeoutOrNull(RECHECK_MILLIS) { types.first { it == 0 } }
        }
    }

    private companion object {
        const val STARTING_MILLIS = 5_000L
        const val RECHECK_MILLIS = 60_000L
    }
}
