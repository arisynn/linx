package dev.linx.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

enum class LinxAppearance(val label: String) {
    SYSTEM("System"), LIGHT("Light"), DARK("Dark");

    companion object {
        val preferenceKey = "appearance"
        fun read(value: String?): LinxAppearance = entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

private data class Palette(
    val background: Color, val panel: Color, val raised: Color, val outline: Color,
    val text: Color, val muted: Color, val accent: Color, val onAccent: Color,
    val success: Color, val warning: Color, val danger: Color, val orange: Color
)

private val night = Palette(
    Color(0xff101b25), Color(0xff15222d), Color(0xff213342), Color(0xff354953),
    Color(0xfff3f7f3), Color(0xffabc1c7), Color(0xff9ae6be), Color(0xff132a21),
    Color(0xff83d4ac), Color(0xffffcb80), Color(0xffffa4ab), Color(0xffffad83)
)
private val day = Palette(
    Color(0xffeef4ee), Color(0xfffafcf8), Color(0xffe2ece3), Color(0xffb8cbbf),
    Color(0xff202e2a), Color(0xff4e625b), Color(0xff146049), Color(0xffffffff),
    Color(0xff21654b), Color(0xff815216), Color(0xffa13145), Color(0xffa34422)
)

private val LocalPalette = staticCompositionLocalOf { night }
val LocalLinxDark = staticCompositionLocalOf { true }

object LinxColors {
    val Bg @Composable get() = LocalPalette.current.background
    val Surface @Composable get() = LocalPalette.current.panel
    val SurfaceElevated @Composable get() = LocalPalette.current.raised
    val Border @Composable get() = LocalPalette.current.outline
    val Accent @Composable get() = LocalPalette.current.accent
    val OnAccent @Composable get() = LocalPalette.current.onAccent
    val Emerald @Composable get() = LocalPalette.current.success
    val Amber @Composable get() = LocalPalette.current.warning
    val Rose @Composable get() = LocalPalette.current.danger
    val TextPrimary @Composable get() = LocalPalette.current.text
    val TextSecondary @Composable get() = LocalPalette.current.muted
    val FirefoxOrange @Composable get() = LocalPalette.current.orange
    val TerminalGreen @Composable get() = LocalPalette.current.success
}

private fun scheme(dark: Boolean, palette: Palette) =
    (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = palette.accent,
        onPrimary = palette.onAccent,
        primaryContainer = palette.raised,
        onPrimaryContainer = palette.text,
        secondary = palette.success,
        onSecondary = palette.onAccent,
        secondaryContainer = palette.raised,
        onSecondaryContainer = palette.text,
        background = palette.background,
        onBackground = palette.text,
        surface = palette.panel,
        onSurface = palette.text,
        surfaceVariant = palette.raised,
        onSurfaceVariant = palette.muted,
        surfaceContainer = palette.panel,
        surfaceContainerLow = palette.background,
        surfaceContainerHigh = palette.raised,
        outline = palette.outline,
        outlineVariant = palette.outline,
        error = palette.danger
    )

private val darkScheme = scheme(true, night)
private val lightScheme = scheme(false, day)
private val typography = Typography(
    headlineLarge = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.SemiBold),
    headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 21.sp, lineHeight = 27.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontFamily = FontFamily.SansSerif),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontFamily = FontFamily.SansSerif),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
)
private val shapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Suppress("DEPRECATION")
@Composable
fun LinxTheme(appearance: LinxAppearance, content: @Composable () -> Unit) {
    val dark = when (appearance) {
        LinxAppearance.SYSTEM -> isSystemInDarkTheme()
        LinxAppearance.LIGHT -> false
        LinxAppearance.DARK -> true
    }
    val palette = if (dark) night else day
    val view = LocalView.current
    val activity = view.context as? Activity
    SideEffect {
        activity?.window?.let { window ->
            window.statusBarColor = palette.background.toArgb()
            window.navigationBarColor = palette.panel.toArgb()
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
    CompositionLocalProvider(LocalPalette provides palette, LocalLinxDark provides dark) {
        MaterialTheme(if (dark) darkScheme else lightScheme, shapes = shapes, typography = typography, content = content)
    }
}
