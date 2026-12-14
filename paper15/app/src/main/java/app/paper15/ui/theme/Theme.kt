package app.paper15.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.paper15.data.ThemeMode

/** Colours beyond Material's scheme: green/red are reserved for up/down and P&L only. */
@Immutable
data class Palette(
    val up: Color,
    val down: Color,
    val onUp: Color,
    val onDown: Color,
    val hairline: Color,
    val muted: Color,
    val raised: Color,
)

private val DarkPalette = Palette(
    up = Color(0xFF2BD67B), down = Color(0xFFFF5D5D),
    onUp = Color(0xFF04150C), onDown = Color(0xFF1E0505),
    hairline = Color(0xFF1F2227), muted = Color(0xFF8B9099), raised = Color(0xFF14161A),
)
private val LightPalette = Palette(
    up = Color(0xFF0A9A55), down = Color(0xFFD9363E),
    onUp = Color.White, onDown = Color.White,
    hairline = Color(0xFFE6E7EA), muted = Color(0xFF6B7079), raised = Color(0xFFF4F5F7),
)

private val Accent = Color(0xFF8A9BFF)
private val AccentLight = Color(0xFF3F55D9)

private val DarkScheme = darkColorScheme(
    primary = Accent, onPrimary = Color(0xFF0B0C0E),
    primaryContainer = Color(0xFF1D2340), onPrimaryContainer = Color(0xFFDDE1FF),
    secondary = Accent, onSecondary = Color(0xFF0B0C0E),
    secondaryContainer = Color(0xFF1D2340), onSecondaryContainer = Color(0xFFDDE1FF),
    background = Color(0xFF0B0C0E), onBackground = Color(0xFFECEDEF),
    surface = Color(0xFF0B0C0E), onSurface = Color(0xFFECEDEF),
    surfaceVariant = Color(0xFF14161A), onSurfaceVariant = Color(0xFF8B9099),
    surfaceContainerLowest = Color(0xFF08090B), surfaceContainerLow = Color(0xFF101215),
    surfaceContainer = Color(0xFF14161A), surfaceContainerHigh = Color(0xFF191B20),
    surfaceContainerHighest = Color(0xFF1F2227),
    outline = Color(0xFF2C3037), outlineVariant = Color(0xFF1F2227),
    error = Color(0xFFFF5D5D), onError = Color(0xFF1E0505),
)

private val LightScheme = lightColorScheme(
    primary = AccentLight, onPrimary = Color.White,
    primaryContainer = Color(0xFFE4E8FF), onPrimaryContainer = Color(0xFF1A2466),
    secondary = AccentLight, onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4E8FF), onSecondaryContainer = Color(0xFF1A2466),
    background = Color(0xFFFFFFFF), onBackground = Color(0xFF111215),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF111215),
    surfaceVariant = Color(0xFFF4F5F7), onSurfaceVariant = Color(0xFF6B7079),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF8F9FA),
    surfaceContainer = Color(0xFFF4F5F7), surfaceContainerHigh = Color(0xFFEEEFF2),
    surfaceContainerHighest = Color(0xFFE6E7EA),
    outline = Color(0xFFD3D5DA), outlineVariant = Color(0xFFE6E7EA),
    error = Color(0xFFD9363E), onError = Color.White,
)

val LocalPalette = staticCompositionLocalOf { DarkPalette }

/** Tabular figures everywhere so prices and timers never jitter as digits change. */
private const val TNUM = "tnum"

private fun t(size: Int, weight: FontWeight, line: Int, tracking: Double = 0.0) = TextStyle(
    fontSize = size.sp, fontWeight = weight, lineHeight = line.sp, letterSpacing = tracking.sp, fontFeatureSettings = TNUM,
)

private val AppTypography = Typography(
    displayLarge = t(56, FontWeight.Medium, 60, -1.5),
    displayMedium = t(44, FontWeight.Medium, 48, -1.0),
    displaySmall = t(34, FontWeight.Medium, 40, -0.5),
    headlineLarge = t(28, FontWeight.Medium, 34, -0.25),
    headlineMedium = t(24, FontWeight.Medium, 30),
    headlineSmall = t(20, FontWeight.Medium, 26),
    titleLarge = t(18, FontWeight.SemiBold, 24),
    titleMedium = t(16, FontWeight.SemiBold, 22),
    titleSmall = t(14, FontWeight.SemiBold, 20),
    bodyLarge = t(16, FontWeight.Normal, 24),
    bodyMedium = t(14, FontWeight.Normal, 20),
    bodySmall = t(12, FontWeight.Normal, 16),
    labelLarge = t(14, FontWeight.SemiBold, 20),
    labelMedium = t(12, FontWeight.Medium, 16, 0.2),
    labelSmall = t(11, FontWeight.Medium, 16, 0.6),
)

/** 8pt grid. */
object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 16.dp
    val l = 24.dp
    val xl = 32.dp
    val xxl = 48.dp
}

@Composable
fun Paper15Theme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val scheme: ColorScheme = if (dark) DarkScheme else LightScheme
    MaterialTheme(colorScheme = scheme, typography = AppTypography) {
        // Material 3 leaves LocalContentColor at black unless a Surface sets it; set it
        // here so bare Text on the dark background is readable.
        CompositionLocalProvider(
            LocalContentColor provides scheme.onSurface,
            LocalPalette provides if (dark) DarkPalette else LightPalette,
            content = content,
        )
    }
}

object P {
    val palette: Palette @Composable get() = LocalPalette.current
}
