package com.elena.explorer

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

@Composable
fun ElenaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFFFF6FB5),
            onPrimary = Color(0xFF3A0020),
            secondary = Color(0xFFB69DFF),
            background = Color(0xFF111118),
            onBackground = Color(0xFFEDEDF5),
            surface = Color(0xFF1A1A24),
            onSurface = Color(0xFFEDEDF5),
            surfaceVariant = Color(0xFF262633),
            onSurfaceVariant = Color(0xFFC9C9D6),
            outline = Color(0xFF4A4A5C),
            error = Color(0xFFFF8A80),
        ),
        content = content,
    )
}
