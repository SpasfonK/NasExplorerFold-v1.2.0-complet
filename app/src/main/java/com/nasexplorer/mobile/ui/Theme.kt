package com.nasexplorer.mobile.ui

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import com.nasexplorer.mobile.data.AppThemeMode

object NasColors {
    val Accent = Color(0xFF38BDF8)
    val AccentDark = Color(0xFF0284C7)
    val Emerald = Color(0xFF34D399)
    val Amber = Color(0xFFFBBF24)
    val Rose = Color(0xFFFB7185)
    val Violet = Color(0xFFA78BFA)

    fun colorScheme(mode: AppThemeMode) = when (mode) {
        AppThemeMode.OLED_PURE -> darkColorScheme(
            primary = Accent,
            onPrimary = Color(0xFF04131D),
            secondary = Emerald,
            background = Color(0xFF000000),
            surface = Color(0xFF0A0D12),
            surfaceVariant = Color(0xFF141923),
            onBackground = Color(0xFFF1F5F9),
            onSurface = Color(0xFFF1F5F9),
            onSurfaceVariant = Color(0xFF94A3B8),
            outline = Color(0xFF1E293B)
        )
        AppThemeMode.MIDNIGHT -> darkColorScheme(
            primary = Accent,
            onPrimary = Color(0xFF04131D),
            secondary = Emerald,
            background = Color(0xFF0B0E14),
            surface = Color(0xFF131822),
            surfaceVariant = Color(0xFF1C2333),
            onBackground = Color(0xFFF1F5F9),
            onSurface = Color(0xFFF1F5F9),
            onSurfaceVariant = Color(0xFF94A3B8),
            outline = Color(0xFF283247)
        )
    }
}
