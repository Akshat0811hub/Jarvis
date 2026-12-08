package com.jarvis.ecosystem.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Project J.A.R.V.I.S. v3.0 — Graphite & Soft Indigo Communication Assistant Palette
val CanvasBlack = Color(0xFF0D0F14)
val CharcoalSurface = Color(0xFF151922)
val ElevatedSurface = Color(0xFF1D2330)
val ConsoleBorder = Color(0xFF283042)
val AccentTeal = Color(0xFFA8B6FF)      // Soft Indigo primary accent guiding next actions
val ConfirmedMint = Color(0xFF55E6C1)   // Mint reserved for confirmed results
val TextPrimary = Color(0xFFF2F4F8)
val TextSecondary = Color(0xFFA9B3C5)
val WarningAmber = Color(0xFFF5B041)    // Amber for items waiting on owner
val DangerRed = Color(0xFFF05252)       // Red for critical actions

private val JarvisColorScheme = darkColorScheme(
    primary = AccentTeal,
    onPrimary = CanvasBlack,
    secondary = ConfirmedMint,
    onSecondary = CanvasBlack,
    background = CanvasBlack,
    onBackground = TextPrimary,
    surface = CharcoalSurface,
    onSurface = TextPrimary,
    surfaceVariant = ElevatedSurface,
    onSurfaceVariant = TextSecondary,
    outline = ConsoleBorder,
    error = DangerRed
)

@Composable
fun JarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JarvisColorScheme,
        content = content
    )
}
