package com.jarvis.ecosystem.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Project J.A.R.V.I.S. Private Device Console Palette
val CanvasBlack = Color(0xFF0B1016)
val CharcoalSurface = Color(0xFF121B25)
val ElevatedSurface = Color(0xFF182433)
val ConsoleBorder = Color(0xFF223244)
val AccentTeal = Color(0xFF55E6C1)
val TextPrimary = Color(0xFFEDF4F7)
val TextSecondary = Color(0xFF9CADBB)
val WarningAmber = Color(0xFFF5B041)
val DangerRed = Color(0xFFF05252)

private val JarvisColorScheme = darkColorScheme(
    primary = AccentTeal,
    onPrimary = CanvasBlack,
    secondary = AccentTeal,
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
