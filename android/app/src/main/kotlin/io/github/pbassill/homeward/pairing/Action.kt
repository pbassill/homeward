package io.github.pbassill.homeward.pairing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import io.github.pbassill.homeward.contract.PairingError
import io.github.pbassill.homeward.contract.PairingException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One thing at a time that takes a while and can go wrong. */
internal class Action(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<PairingError?>(null)
        private set

    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                work()
            } catch (e: PairingException) {
                error = e.error
            } finally {
                busy = false
            }
        }
    }

    fun forget() {
        error = null
    }
}

@Composable
internal fun rememberAction(): Action {
    val scope = rememberCoroutineScope()
    return remember { Action(scope) }
}
