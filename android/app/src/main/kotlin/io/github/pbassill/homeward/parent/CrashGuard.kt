package io.github.pbassill.homeward.parent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.contract.StoreArea
import io.github.pbassill.homeward.contract.Stores
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer

/**
 * The map and the player run native code that no try/catch can stop from ending the app. Each is noted
 * on disk while it starts. If the note is still there the next time the app runs, that part is left
 * out until a parent asks for it, so that it cannot bring an SOS screen down again and again.
 */
class CrashGuard(stores: Stores, private val scope: CoroutineScope) {
    private val starting = stores.open("parent-crash-guard", StoreArea.DEVICE, SetSerializer(String.serializer()), emptySet())
    private val distrusted = MutableStateFlow(starting.value.value)
    val stopped = distrusted.asStateFlow()

    suspend fun begin(part: String) {
        starting.update { it + part }
    }

    fun settled(part: String) {
        scope.launch { starting.update { it - part } }
    }

    fun tryAgain(part: String) {
        distrusted.update { it - part }
    }

    companion object {
        const val MAP = "map"
        const val PLAYER = "player"
        const val SETTLE_MILLIS = 10_000L
    }
}

/** Shows [content], unless [part] ended the app the last time it started. */
@Composable
fun Guarded(guard: CrashGuard, part: String, stoppedText: String, content: @Composable () -> Unit) {
    val stopped by guard.stopped.collectAsStateWithLifecycle()
    if (part in stopped) {
        Notice(stoppedText, NoticeKind.PROBLEM)
        SecondaryButton(stringResource(R.string.parent_try_again), { guard.tryAgain(part) })
        return
    }
    var noted by remember(part) { mutableStateOf(false) }
    LaunchedEffect(part) {
        guard.begin(part)
        noted = true
        delay(CrashGuard.SETTLE_MILLIS)
        guard.settled(part)
    }
    DisposableEffect(part) { onDispose { guard.settled(part) } }
    if (noted) content()
}
