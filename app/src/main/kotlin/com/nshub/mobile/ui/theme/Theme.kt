package com.nshub.mobile.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val NshubDarkColors = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF062030),
    secondary = Color(0xFF10B981),
    onSecondary = Color(0xFF04261B),
    tertiary = Color(0xFFF59E0B),
    background = Color(0xFF0B1120),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF111827),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFF94A3B8),
    error = Color(0xFFEF4444),
)

@Composable
fun NSHUBMobileTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NshubDarkColors,
        content = content,
    )
}
