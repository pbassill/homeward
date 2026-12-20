package io.github.pbassill.homeward.alert.recording

import android.content.Context
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import io.github.pbassill.homeward.Logs
import io.github.pbassill.homeward.R
import io.github.pbassill.homeward.alert.key
import io.github.pbassill.homeward.alert.textFor
import io.github.pbassill.homeward.contract.Graph
import io.github.pbassill.homeward.parent.CrashGuard
import io.github.pbassill.homeward.parent.Guarded
import io.github.pbassill.homeward.parent.Times
import io.github.pbassill.homeward.parent.parentParts
import io.github.pbassill.homeward.parent.rememberNow
import io.github.pbassill.homeward.ui.Body
import io.github.pbassill.homeward.ui.LocalGraph
import io.github.pbassill.homeward.ui.Notice
import io.github.pbassill.homeward.ui.NoticeKind
import io.github.pbassill.homeward.ui.Page
import io.github.pbassill.homeward.ui.PrimaryButton
import io.github.pbassill.homeward.ui.SecondaryButton
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** A recording that the relay holds, opened from the list. [argument] is the SOS id and the phone, with a colon between. */
@Composable
fun RecordingScreen(argument: String?) {
    val parts = parentParts()
    val alerts by parts.alerts.alerts.collectAsStateWithLifecycle()
    val (sosId, device) = argument.orEmpty().split(':').takeIf { it.size == 2 } ?: return
    val alert = alerts.firstOrNull { it.key == argument }
    Page(stringResource(R.string.alert_recording_title)) {
        Guarded(parts.crashGuard, CrashGuard.PLAYER, stringResource(R.string.alert_player_stopped)) {
            RecordingView(sosId, device, isLive = alert?.isActive == true)
        }
        EvidenceButtons(sosId, device, alert)
    }
}

/** Everything that playing needs, made together and let go together. */
@OptIn(UnstableApi::class)
private class PlayerHolder(context: Context, graph: Graph, sosId: String, device: String, onBroken: () -> Unit) {
    var shape by mutableFloatStateOf(16f / 9)
        private set

    // A fault in playing must stay here. It must not end the app in the middle of an SOS.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, e ->
            Logs.warn("the player failed", e)
            onBroken()
        },
    )
    private val sound = ExoDeck(context, picture = false)
    val picture = ExoDeck(context, picture = true) { shape = it.coerceIn(0.4f, 2.5f) }
    val player = RecordingPlayer(sosId, device, graph.mediaDownload, graph.clock, sound, picture, scope)

    fun close() {
        scope.cancel()
        sound.release()
        picture.release()
    }

    companion object {
        fun orNull(create: () -> PlayerHolder): PlayerHolder? = try {
            create()
        } catch (e: RuntimeException) {
            Logs.warn("the player did not start", e)
            null
        } catch (e: LinkageError) {
            Logs.warn("the player did not start", e)
            null
        }
    }
}

/** Plays what has arrived, and goes on as more does. */
@Composable
fun RecordingView(sosId: String, device: String, isLive: Boolean) {
    val context = LocalContext.current
    val graph = LocalGraph.current
    var attempt by remember { mutableIntStateOf(0) }
    var broken by remember(attempt) { mutableStateOf(false) }
    val live by rememberUpdatedState(isLive)
    val holder = remember(graph, sosId, device, attempt) {
        PlayerHolder.orNull { PlayerHolder(context.applicationContext, graph, sosId, device) { broken = true } }
    }
    DisposableEffect(holder) {
        holder?.player?.start { live }
        onDispose { holder?.close() }
    }
    if (holder == null || broken) {
        Notice(stringResource(R.string.alert_player_failed), NoticeKind.PROBLEM)
        SecondaryButton(stringResource(R.string.parent_try_again), { attempt++ })
        return
    }
    val state by holder.player.state.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.started) Picture(holder, state.hasPicture)
        Status(state, isLive)
        Controls(holder.player, state, isLive)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun Picture(holder: PlayerHolder, hasPicture: Boolean) {
    Box(Modifier.fillMaxWidth().heightIn(max = 420.dp).background(Color.Black), Alignment.Center) {
        // It stays in place without a picture, because the player needs somewhere to draw the next one.
        AndroidView(
            factory = { TextureView(it).also(holder.picture::attach) },
            modifier = Modifier.aspectRatio(holder.shape).alpha(if (hasPicture) 1f else 0f),
            onRelease = holder.picture::detach,
        )
    }
    if (!hasPicture) Body(stringResource(R.string.alert_no_picture))
}

@Composable
private fun Status(state: RecordingState, isLive: Boolean) {
    val now by rememberNow(everyMillis = 60_000)
    state.trouble?.let { Notice(stringResource(textFor(it)), NoticeKind.PROBLEM) }
    if (!state.loaded) {
        if (state.trouble == null) Body(stringResource(R.string.alert_recording_loading))
        return
    }
    if (state.arrived == 0) {
        Body(stringResource(if (isLive) R.string.alert_recording_none_yet else R.string.alert_recording_none))
        return
    }
    Body(pluralStringResource(R.plurals.alert_segments, state.arrived, state.arrived))
    state.newest?.let { Body(stringResource(R.string.alert_recording_newest, Times.exactly(it, now))) }
    if (state.missing > 0) Body(pluralStringResource(R.plurals.alert_segments_missing, state.missing, state.missing))
    if (state.unplayable > 0) {
        Notice(pluralStringResource(R.plurals.alert_segments_unplayable, state.unplayable, state.unplayable), NoticeKind.PROBLEM)
    }
    val moment = state.moment
    if (state.silenced) {
        Notice(stringResource(R.string.alert_recording_silenced))
        // Without a picture nothing moves, so nothing may look as though it did.
        if (!state.hasPicture && !state.paused) return
    }
    when {
        !state.started -> Unit
        state.paused -> Body(stringResource(R.string.alert_recording_paused))
        moment != null -> Body(stringResource(R.string.alert_recording_moment, Times.exactly(moment, now)))
        isLive -> Body(stringResource(R.string.alert_recording_waiting))
        else -> Body(stringResource(R.string.alert_recording_finished))
    }
}

@Composable
private fun Controls(player: RecordingPlayer, state: RecordingState, isLive: Boolean) {
    if (state.arrived == 0) return
    if (isLive) {
        PrimaryButton(stringResource(R.string.alert_play_live), player::playNewest)
        SecondaryButton(stringResource(R.string.alert_play_start), player::playFromStart)
    } else {
        PrimaryButton(stringResource(R.string.alert_play_start), player::playFromStart)
    }
    if (state.started) {
        val label = stringResource(if (state.paused) R.string.alert_play_on else R.string.alert_play_pause)
        SecondaryButton(label, { player.setPaused(!state.paused) })
    }
}
