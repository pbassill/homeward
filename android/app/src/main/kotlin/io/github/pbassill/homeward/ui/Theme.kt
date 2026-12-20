package io.github.pbassill.homeward.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import io.github.pbassill.homeward.contract.Graph

/** The app's shared parts, for screens. Tests and previews can provide a fake. */
val LocalGraph = staticCompositionLocalOf<Graph> { error("no graph provided") }

private val light = lightColorScheme(
    primary = Color(0xFF1F5C4A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC9EBDD),
    onPrimaryContainer = Color(0xFF07291F),
    secondary = Color(0xFF4A635A),
    background = Color(0xFFFBFDFA),
    surface = Color(0xFFFBFDFA),
    error = Color(0xFFB3261E),
)

private val dark = darkColorScheme(
    primary = Color(0xFF9AD5BF),
    onPrimary = Color(0xFF07382A),
    primaryContainer = Color(0xFF1F5C4A),
    onPrimaryContainer = Color(0xFFC9EBDD),
    secondary = Color(0xFFB1CCC1),
    background = Color(0xFF101512),
    surface = Color(0xFF101512),
    error = Color(0xFFF2B8B5),
)

@Composable
fun HomewardTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) dark else light, content = content)
}
