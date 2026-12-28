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
            primary = Color(0xFFE9E9E6),
            onPrimary = Color(0xFF131415),
            secondary = Color(0xFF7EE2A0),
            onSecondary = Color(0xFF0B2A16),
            tertiary = Color(0xFF7EE2A0),
            background = Color(0xFF131415),
            onBackground = Color(0xFFE9E9E6),
            surface = Color(0xFF1B1C1D),
            onSurface = Color(0xFFE9E9E6),
            surfaceVariant = Color(0xFF1B1C1D),
            onSurfaceVariant = Color(0xFF9A9A95),
            outline = Color(0x24FFFFFF),
            outlineVariant = Color(0x14FFFFFF),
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
