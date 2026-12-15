package com.example.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.example.data.preferences.AccentPreset

@Immutable
data class UdmPalette(
    val isDark: Boolean,
    val outer: Color,
    val canvas: Color,
    val surface: Color,
    val surface2: Color,
    val input: Color,
    val footer: Color,
    val borderSubtle: Color,
    val borderStrong: Color,
    val hairline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val accentFg: Color,
    val accentSoft: Color,
    val danger: Color = Color(0xFFEF4444),
    val dangerBg: Color = Color(0xFF2A1414),
    val dangerBorder: Color = Color(0xFF4A2020)
)

data class AccentColors(
    val hex: Color,
    val fg: Color,
    val soft: Color
)

fun accentColorsFor(preset: AccentPreset): AccentColors = when (preset) {
    AccentPreset.ORANGE -> AccentColors(Color(0xFFFF451A), Color(0xFFFFFFFF), Color(0x24FF451A))
    AccentPreset.LIME -> AccentColors(Color(0xFFB8F53D), Color(0xFF080A08), Color(0x24B8F53D))
    AccentPreset.CYAN -> AccentColors(Color(0xFF1CE8FF), Color(0xFF061214), Color(0x241CE8FF))
    AccentPreset.PINK -> AccentColors(Color(0xFFFF4DA6), Color(0xFFFFFFFF), Color(0x24FF4DA6))
    AccentPreset.VIOLET -> AccentColors(Color(0xFFA78BFA), Color(0xFF0B0814), Color(0x26A78BFA))
    AccentPreset.BLUE -> AccentColors(Color(0xFF4F96FF), Color(0xFFFFFFFF), Color(0x264F96FF))
    AccentPreset.AMBER -> AccentColors(Color(0xFFFBBF24), Color(0xFF141004), Color(0x24FBBF24))
    AccentPreset.MINT -> AccentColors(Color(0xFF4ADE80), Color(0xFF06140B), Color(0x244ADE80))
}

val OledBasePalette = UdmPalette(
    isDark = true,
    outer = Color(0xFF030303),
    canvas = Color(0xFF0A0A0A),
    surface = Color(0xFF141414),
    surface2 = Color(0xFF1C1C1C),
    input = Color(0xFF0D0D0D),
    footer = Color(0xFF0F0F0F),
    borderSubtle = Color(0xFF242424),
    borderStrong = Color(0xFF323232),
    hairline = Color(0x0BFFFFFF),
    textPrimary = Color(0xFFF5F5F5),
    textSecondary = Color(0xFF8A8A8A),
    accent = Color(0xFFFF451A),
    accentFg = Color(0xFFFFFFFF),
    accentSoft = Color(0x24FF451A)
)

val DimBasePalette = UdmPalette(
    isDark = true,
    outer = Color(0xFF0B0E12),
    canvas = Color(0xFF12161C),
    surface = Color(0xFF1A2029),
    surface2 = Color(0xFF232B36),
    input = Color(0xFF151A22),
    footer = Color(0xFF161B22),
    borderSubtle = Color(0xFF2A3340),
    borderStrong = Color(0xFF394557),
    hairline = Color(0x0EFFFFFF),
    textPrimary = Color(0xFFF1F5F9),
    textSecondary = Color(0xFF94A3B8),
    accent = Color(0xFFFF451A),
    accentFg = Color(0xFFFFFFFF),
    accentSoft = Color(0x24FF451A)
)

val LightBasePalette = UdmPalette(
    isDark = false,
    outer = Color(0xFFE5E7EB),
    canvas = Color(0xFFF4F4F5),
    surface = Color(0xFFFFFFFF),
    surface2 = Color(0xFFF0F0F2),
    input = Color(0xFFF8F8FA),
    footer = Color(0xFFFFFFFF),
    borderSubtle = Color(0xFFE2E2E6),
    borderStrong = Color(0xFFCFCFD6),
    hairline = Color(0x0F000000),
    textPrimary = Color(0xFF111111),
    textSecondary = Color(0xFF66666E),
    accent = Color(0xFFFF451A),
    accentFg = Color(0xFFFFFFFF),
    accentSoft = Color(0x24FF451A),
    danger = Color(0xFFDC2626),
    dangerBg = Color(0xFFFEE2E2),
    dangerBorder = Color(0xFFFCA5A5)
)
