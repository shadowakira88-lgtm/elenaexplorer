package com.elena.explorer

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color

@OptIn(ExperimentalMaterial3Api::class)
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
    ) {
        // Make the focus highlight strong, so keypad / D-pad users can see where they are.
        CompositionLocalProvider(
            LocalRippleConfiguration provides RippleConfiguration(
                rippleAlpha = RippleAlpha(draggedAlpha = 0.3f, focusedAlpha = 0.5f, hoveredAlpha = 0.2f, pressedAlpha = 0.3f),
            ),
        ) { content() }
    }
}
