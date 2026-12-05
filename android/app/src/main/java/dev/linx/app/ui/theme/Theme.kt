package dev.linx.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object LinxColors {
    val Bg = Color(0xFF080A0F)
    val Surface = Color(0xFF10141D)
    val SurfaceElevated = Color(0xFF171D29)
    val Border = Color(0xFF222B3B)
    val Cyan = Color(0xFF38BDF8)
    val Emerald = Color(0xFF2DD4BF)
    val Amber = Color(0xFFF59E0B)
    val Rose = Color(0xFFF43F5E)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF8B9BB4)
    val FirefoxOrange = Color(0xFFFF7139)
    val TerminalGreen = Color(0xFF34D399)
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
