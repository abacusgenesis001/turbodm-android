package com.turbodm.downloader.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Navy950 = Color(0xFF0B1220)
val Navy900 = Color(0xFF111A2C)
val Navy850 = Color(0xFF162238)
val Navy800 = Color(0xFF1D2D47)
val SlateBorder = Color(0xFF283A57)

val CyanPrimary = Color(0xFF38BDF8)
val CyanDeep = Color(0xFF0284C7)
val EmeraldDone = Color(0xFF22C55E)
val AmberPause = Color(0xFFF59E0B)
val CoralError = Color(0xFFF87171)

private val DarkColorScheme = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = Color(0xFF041A29),
    primaryContainer = Color(0xFF0C3654),
    onPrimaryContainer = Color(0xFFBDE9FF),
    secondary = Color(0xFF22D3EE),
    onSecondary = Color(0xFF042026),
    background = Navy950,
    onBackground = Color(0xFFE6EEF8),
    surface = Navy900,
    onSurface = Color(0xFFE6EEF8),
    surfaceVariant = Navy850,
    onSurfaceVariant = Color(0xFF9FB0C8),
    outline = SlateBorder,
    error = CoralError,
    onError = Color(0xFF2B0808)
)

private val LightColorScheme = lightColorScheme(
    primary = CyanDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD8F0FF),
    onPrimaryContainer = Color(0xFF062C42),
    secondary = Color(0xFF0891B2),
    onSecondary = Color.White,
    background = Color(0xFFF1F5F9),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFDC2626),
    onError = Color.White
)

@Composable
fun TurboDmTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        content = content
    )
}
