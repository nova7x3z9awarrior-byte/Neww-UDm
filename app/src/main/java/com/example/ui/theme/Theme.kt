package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.example.data.preferences.AccentPreset
import com.example.data.preferences.ThemeMode

val LocalUdmPalette = staticCompositionLocalOf { OledBasePalette }

@Composable
fun UdmTheme(
    themeMode: ThemeMode = ThemeMode.OLED,
    accentPreset: AccentPreset = AccentPreset.ORANGE,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val basePalette = when (themeMode) {
        ThemeMode.OLED -> OledBasePalette
        ThemeMode.DIM -> DimBasePalette
        ThemeMode.LIGHT -> LightBasePalette
        ThemeMode.SYSTEM -> if (systemDark) OledBasePalette else LightBasePalette
    }
    val accent = accentColorsFor(accentPreset)
    val palette = basePalette.copy(
        accent = accent.hex,
        accentFg = accent.fg,
        accentSoft = accent.soft
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = !palette.isDark
                    isAppearanceLightNavigationBars = !palette.isDark
                }
            }
        }
    }

    val colorScheme = if (palette.isDark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentFg,
            background = palette.canvas,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.borderSubtle,
            error = palette.danger
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentFg,
            background = palette.canvas,
            onBackground = palette.textPrimary,
            surface = palette.surface,
            onSurface = palette.textPrimary,
            surfaceVariant = palette.surface2,
            onSurfaceVariant = palette.textSecondary,
            outline = palette.borderSubtle,
            error = palette.danger
        )
    }

    val selectionColors = remember(palette.accent) {
        TextSelectionColors(
            handleColor = palette.accent,
            backgroundColor = palette.accent.copy(alpha = 0.28f)
        )
    }

    CompositionLocalProvider(
        LocalUdmPalette provides palette,
        LocalTextSelectionColors provides selectionColors
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = UdmTypography,
            content = content
        )
    }
}
