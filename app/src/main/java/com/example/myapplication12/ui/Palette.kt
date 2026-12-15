package com.example.myapplication12.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** 播放器与弹层共用的昼夜配色。 */
data class Palette(
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val border: Color,
    val text: Color,
    val text2: Color,
    val accent: Color,
    val onAccent: Color,
    val accent2: Color,
    val playing: Color,
    val isDark: Boolean,
)

val LightPalette = Palette(
    bg = Color(0xFFF3F2EC),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFEFF3EE),
    border = Color(0xFFD6DFD7),
    text = Color(0xFF172F2A),
    text2 = Color(0xFF526860),
    accent = Color(0xFF226554),
    onAccent = Color.White,
    accent2 = Color(0xFF92532F),
    playing = Color(0xFF226554),
    isDark = false,
)

val DarkPalette = Palette(
    bg = Color(0xFF101B19),
    surface = Color(0xFF1B2824),
    surface2 = Color(0xFF253630),
    border = Color(0xFF3B5048),
    text = Color(0xFFECF3EA),
    text2 = Color(0xFFB0C3B8),
    accent = Color(0xFF8BD3B7),
    onAccent = Color(0xFF0B302A),
    accent2 = Color(0xFFF1AF84),
    playing = Color(0xFF8BD3B7),
    isDark = true,
)

val LocalPalette = staticCompositionLocalOf { LightPalette }

@Composable
fun CaihMusicTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val palette = if (dark) DarkPalette else LightPalette
    val scheme = if (dark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            secondary = palette.accent2,
            background = palette.bg,
            onBackground = palette.text,
            surface = palette.surface,
            onSurface = palette.text,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.text2,
            outline = palette.border,
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.onAccent,
            secondary = palette.accent2,
            background = palette.bg,
            onBackground = palette.text,
            surface = palette.surface,
            onSurface = palette.text,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.text2,
            outline = palette.border,
        )
    }
    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(colorScheme = scheme, typography = Typography(), content = content)
    }
}
