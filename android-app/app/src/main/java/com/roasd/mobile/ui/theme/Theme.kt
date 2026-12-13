package com.roasd.mobile.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Oat + One UI minimalist neutral palette with a single calm accent
private val OatLightColors = lightColorScheme(
    primary = Color(0xFF1A64DB),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE7F0FF),
    onPrimaryContainer = Color(0xFF0B357A),
    secondary = Color(0xFF4F5D75),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEEF1F6),
    onSecondaryContainer = Color(0xFF232C3B),
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF14181F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF14181F),
    surfaceVariant = Color(0xFFF0F2F6),
    onSurfaceVariant = Color(0xFF5A6577),
    outline = Color(0xFFD5DCE6),
    outlineVariant = Color(0xFFE4E8EF),
    error = Color(0xFFC93434),
    onError = Color(0xFFFFFFFF),
)

private val OatDarkColors = darkColorScheme(
    primary = Color(0xFF6EA8FF),
    onPrimary = Color(0xFF062559),
    primaryContainer = Color(0xFF163260),
    onPrimaryContainer = Color(0xFFD8E7FF),
    secondary = Color(0xFF9AA7BC),
    onSecondary = Color(0xFF1B2330),
    secondaryContainer = Color(0xFF202733),
    onSecondaryContainer = Color(0xFFD6DEE9),
    background = Color(0xFF0E1116),
    onBackground = Color(0xFFF1F4F9),
    surface = Color(0xFF161B22),
    onSurface = Color(0xFFF1F4F9),
    surfaceVariant = Color(0xFF1E242E),
    onSurfaceVariant = Color(0xFF9AA5B6),
    outline = Color(0xFF333D4D),
    outlineVariant = Color(0xFF262E3B),
    error = Color(0xFFFF7A7A),
    onError = Color(0xFF4A0A0A),
)

@Composable
fun RoasdMobileTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> OatDarkColors
        else -> OatLightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
