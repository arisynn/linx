package dev.linx.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object LinxColors {
    val Bg = Color(0xFF0A0D12)
    val Surface = Color(0xFF121824)
    val SurfaceElevated = Color(0xFF1B2434)
    val Border = Color(0xFF263348)
    val Cyan = Color(0xFF22D3EE)
    val Emerald = Color(0xFF34D399)
    val Amber = Color(0xFFFBBF24)
    val Rose = Color(0xFFF43F5E)
    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val FirefoxOrange = Color(0xFFFF7139)
    val TerminalGreen = Color(0xFF10B981)
}

private val LinxDarkScheme = darkColorScheme(
    primary = LinxColors.Cyan,
    onPrimary = LinxColors.Bg,
    secondary = LinxColors.Emerald,
    onSecondary = LinxColors.Bg,
    background = LinxColors.Bg,
    onBackground = LinxColors.TextPrimary,
    surface = LinxColors.Surface,
    onSurface = LinxColors.TextPrimary,
    surfaceVariant = LinxColors.SurfaceElevated,
    onSurfaceVariant = LinxColors.TextSecondary,
    outline = LinxColors.Border,
    error = LinxColors.Rose
)

@Composable
fun LinxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LinxDarkScheme,
        content = content
    )
}
