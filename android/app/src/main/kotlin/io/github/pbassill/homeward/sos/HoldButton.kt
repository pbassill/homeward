package io.github.pbassill.homeward.sos

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

const val HOLD_MILLIS = 1_500L

/** The colour of everything that means SOS. White on it has a contrast of 6.5 to 1, in light and dark. */
val SosRed = Color(0xFFB3261E)

/**
 * The SOS button. Only letting go cancels: a finger that slides off it, as a frightened child's may, does
 * not. A screen reader's double-tap-and-hold, or its menu of actions, works at once.
 */
@Composable
fun HoldButton(label: String, description: String, actionLabel: String, onHeld: () -> Unit, modifier: Modifier = Modifier) {
    val held by rememberUpdatedState(onHeld)
    var holding by remember { mutableStateOf(false) }
    Box(
        modifier
            .size(264.dp)
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
                onLongClick(actionLabel) {
                    held()
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    holding = true
                    try {
                        val released = withTimeoutOrNull(HOLD_MILLIS) {
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                                if (event.changes.none { it.pressed }) break
                            }
                        }
                        if (released == null) held()
                    } finally {
                        holding = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Ring(holding)
        Box(
            Modifier.fillMaxSize().padding(24.dp).clip(CircleShape).background(SosRed),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, color = Color.White, fontSize = 56.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Fills while the button is held. It shows the time but does not measure it, so switched-off animations do no harm. */
@Composable
private fun Ring(holding: Boolean) {
    var part by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(holding) {
        part = 0f
        if (!holding) return@LaunchedEffect
        val start = withFrameMillis { it }
        while (part < 1f) withFrameMillis { part = ((it - start) / HOLD_MILLIS.toFloat()).coerceAtMost(1f) }
    }
    Canvas(Modifier.fillMaxSize().padding(8.dp)) {
        val stroke = Stroke(12.dp.toPx(), cap = StrokeCap.Round)
        drawArc(SosRed.copy(alpha = 0.25f), 0f, 360f, useCenter = false, style = stroke)
        if (part > 0f) drawArc(SosRed, -90f, 360f * part, useCenter = false, style = stroke)
    }
}
