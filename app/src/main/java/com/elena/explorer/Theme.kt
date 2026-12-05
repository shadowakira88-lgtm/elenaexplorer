package com.elena.explorer

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

@Composable
fun ElenaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF5AA9FF),
            onPrimary = Color(0xFF00315C),
            secondary = Color(0xFF8FC4FF),
            background = Color(0xFF0D1520),
            onBackground = Color(0xFFE6EEF9),
            surface = Color(0xFF142030),
            onSurface = Color(0xFFE6EEF9),
            surfaceVariant = Color(0xFF1D2D42),
            onSurfaceVariant = Color(0xFFBFD0E6),
            outline = Color(0xFF3C5270),
            error = Color(0xFFFF8A80),
        ),
        content = content,
    )
}
