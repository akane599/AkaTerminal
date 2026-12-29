package com.ivarna.akassh.ui.theme

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * Night (the scene: a phone at night, long sessions): sumi ground, the indigo dyes stepping up
 * for surfaces, akane as the one accent. Shiro-ai is secondary (older screens use `secondary`
 * for accent text, so it must read as text), yamabuki is tertiary, tsutsuji is error.
 */
private val DarkColorScheme = darkColorScheme(
    primary = Iro.Akane,
    onPrimary = Color.White,
    primaryContainer = Iro.AkaneWell,
    onPrimaryContainer = Color(0xFFFFD9D6),
    inversePrimary = Iro.Kokiake,
    secondary = Iro.ShiroAi,
    onSecondary = Iro.InkText,
    secondaryContainer = Iro.Konjo,
    onSecondaryContainer = Iro.Shironeri,
    tertiary = Iro.Yamabuki,
    onTertiary = Iro.InkText,
    tertiaryContainer = Color(0xFF3A2C00),
    onTertiaryContainer = Color(0xFFFFE6A6),
    background = Iro.Sumi,
    onBackground = Iro.Shironeri,
    surface = Iro.Sumi,
    onSurface = Iro.Shironeri,
    surfaceVariant = Iro.Kon,
    onSurfaceVariant = Iro.Ginnezumi,
    surfaceTint = Iro.Sumi,
    inverseSurface = Iro.Shironeri,
    inverseOnSurface = Iro.InkText,
    error = Iro.Tsutsuji,
    onError = Iro.InkText,
    errorContainer = Color(0xFF4A1030),
    onErrorContainer = Color(0xFFFFD6E6),
    outline = Iro.Ai,
    outlineVariant = Iro.Hanada,
    scrim = Color(0xFF000000),
    surfaceBright = Iro.Konjo,
    surfaceDim = Iro.Sumi,
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Iro.Kachi,
    surfaceContainer = Iro.Kachi2,
    surfaceContainerHigh = Iro.Kon,
    surfaceContainerHighest = Iro.Konjo,
)

/**
 * Colours Material 3 has no role for: the chrome under the terminal, the containers every
 * control sits in (so a button never reads as bare text), and the horizon line.
 */
@Immutable
data class AkaInks(
    /**
     * The chrome beside the terminal: the drawer sheet, and the sunken fill of a disabled
     * button. The extra-keys bar sits on [com.ivarna.akassh.ui.theme.TerminalBackground].
     */
    val chrome: Color,
    val onChrome: Color,
    val onChromeMuted: Color,
    /** A resting container: list rows, key caps, secondary buttons, cards. */
    val tile: Color,
    /** A pressed container, and the selected one (with [controlLine] as its edge). */
    val tilePressed: Color,
    /** A container's quiet edge. */
    val tileEdge: Color,
    /**
     * A control's edge (secondary buttons, selected tiles, switch tracks, key caps while
     * pressed; at rest they take [tileEdge]): ≥ 3:1 on the ground.
     */
    val controlLine: Color,
    /** Primary fills: akane, its pressed dye and the text on it. */
    val primaryFill: Color,
    val primaryPressed: Color,
    val onPrimaryFill: Color,
    /** The horizon: akane at the edges, shu at the brightest point. */
    val horizon: Color,
    val horizonGlow: Color,
    /** State inks: always paired with a [com.ivarna.akassh.ui.components.aka.StatusMark] form. */
    val running: Color,
    val held: Color,
    val failed: Color,
)

private val DarkInks = AkaInks(
    chrome = Iro.Kachi,
    onChrome = Iro.Shironeri,
    onChromeMuted = Iro.Ginnezumi,
    tile = Iro.Kon,
    tilePressed = Iro.Konjo,
    tileEdge = Iro.Hanada,
    controlLine = Iro.Ai,
    primaryFill = Iro.Akane,
    primaryPressed = Iro.Kokiake,
    onPrimaryFill = Color.White,
    horizon = Iro.Akane,
    horizonGlow = Iro.Shu,
    running = Iro.Wakatake,
    held = Iro.Yamabuki,
    failed = Iro.Tsutsuji,
)

val LocalAkaInks = staticCompositionLocalOf { DarkInks }

/** Entry point for the inks that have no Material role. */
object AkaTheme {
    val inks: AkaInks
        @Composable @ReadOnlyComposable get() = LocalAkaInks.current
}

/**
 * App theme. There is no dynamic (wallpaper) colour: AkaSSH has one fixed dark set of traditional
 * colours, and wallpaper hues leaking into the shell made it drift per phone. The system bars
 * are transparent (MainActivity draws edge to edge); the theme only picks their icon colour.
 */
@Composable
fun AkaSshTheme(
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    if (LocalInspectionMode.current) usePreviewFontFiles()
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }

    CompositionLocalProvider(LocalAkaInks provides DarkInks) {
        MaterialTheme(
            colorScheme = DarkColorScheme,
            typography = Typography,
            shapes = AkaShapes,
            content = content,
        )
    }
}
