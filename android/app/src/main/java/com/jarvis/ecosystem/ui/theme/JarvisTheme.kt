package com.jarvis.ecosystem.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val MidnightNavy = Color(0xFF060A14)
val GraphiteBlack = Color(0xFF0D1321)
val GlassSurface = Color(0xFF141D33)
val GlassBorder = Color(0xFF243456)
val ElectricCyan = Color(0xFF00E5FF)
val SubtleBlue = Color(0xFF3B82F6)
val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)
val JarvisSuccess = Color(0xFF10B981)
val JarvisWarning = Color(0xFFF59E0B)
val JarvisDanger = Color(0xFFEF4444)

private val JarvisColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = MidnightNavy,
    secondary = SubtleBlue,
    background = MidnightNavy,
    onBackground = TextPrimary,
    surface = GlassSurface,
    onSurface = TextPrimary,
    error = JarvisDanger
)

@Composable
fun JarvisTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = JarvisColorScheme,
        content = content
    )
}
