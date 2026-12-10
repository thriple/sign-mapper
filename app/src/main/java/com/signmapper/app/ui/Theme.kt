package com.signmapper.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The app's colours, in one place: one accent, set greys and three status colours. Every screen
 * uses these instead of its own hex values, so chips, buttons and text match.
 */
object Ui {
    val Accent = Color(0xFF4DD0E1)      // buttons, selected chips, splat status
    val Good = Color(0xFFB2FF59)        // done, tracking
    val Warn = Color(0xFFFFD180)        // needs attention
    val Bad = Color(0xFFFF8A80)         // failed, lost
    val Muted = Color(0xFF9E9E9E)       // secondary text
    val Soft = Color(0xFFCFCFCF)        // less important text on dark
    val Panel = Color(0xFF1E1E1E)       // rows and panels
    val Raised = Color(0xFF2A2A2A)      // panels on panels
    val Selected = Color(0xFF243A40)    // a selected row
}

private val scheme = darkColorScheme(
    primary = Ui.Accent,
    onPrimary = Color.Black,
    primaryContainer = Ui.Selected,
    onPrimaryContainer = Color.White,
    secondary = Ui.Accent,
    onSecondary = Color.Black,
    secondaryContainer = Ui.Selected,
    onSecondaryContainer = Color.White,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color(0xFF161616),
    onSurface = Color.White,
    surfaceVariant = Ui.Raised,
    onSurfaceVariant = Ui.Soft,
    surfaceContainerLow = Ui.Panel,
    surfaceContainer = Ui.Panel,
    surfaceContainerHigh = Ui.Raised,
    outline = Color(0xFF5A5A5A),
    outlineVariant = Color(0xFF3A3A3A),
    error = Ui.Bad,
)

@Composable
fun MemapTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, content = content)
