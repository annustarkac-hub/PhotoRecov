package com.phoenix.recovery.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoenix.recovery.core.model.ConfidenceCategory

val Ember = Color(0xFFFF7A3D)
val EmberDeep = Color(0xFFE0561A)
val Gold = Color(0xFFFFC15E)
val Ink = Color(0xFF0E1116)
val InkRaised = Color(0xFF161A22)
val InkHigh = Color(0xFF1E2430)
val Mist = Color(0xFF9AA4B2)

private val DarkScheme = darkColorScheme(
    primary = Ember, onPrimary = Color(0xFF1A0A02), primaryContainer = Color(0xFF4A2210), onPrimaryContainer = Color(0xFFFFDBCB),
    secondary = Gold, onSecondary = Color(0xFF241800), secondaryContainer = Color(0xFF3D2E0E), onSecondaryContainer = Color(0xFFFFE3B0),
    tertiary = Color(0xFF7CC4FF),
    background = Ink, onBackground = Color(0xFFE6E9EE),
    surface = Ink, onSurface = Color(0xFFE6E9EE),
    surfaceVariant = InkHigh, onSurfaceVariant = Mist,
    surfaceContainer = InkRaised, surfaceContainerHigh = InkHigh, surfaceContainerLow = Color(0xFF12161D),
    surfaceContainerHighest = Color(0xFF262D3A), surfaceContainerLowest = Color(0xFF0A0D11),
    outline = Color(0xFF3A4352), outlineVariant = Color(0xFF2A313D),
    error = Color(0xFFFF5C6C),
)

private val LightScheme = lightColorScheme(
    primary = EmberDeep, onPrimary = Color.White, primaryContainer = Color(0xFFFFDBCB), onPrimaryContainer = Color(0xFF3A1300),
    secondary = Color(0xFF8A5A00), secondaryContainer = Color(0xFFFFE3B0),
    tertiary = Color(0xFF00629E),
    background = Color(0xFFF8F6F4), surface = Color(0xFFF8F6F4),
    surfaceContainer = Color(0xFFEFEBE8), surfaceContainerHigh = Color(0xFFE8E3DF), surfaceContainerLow = Color(0xFFF3F0ED),
    surfaceContainerHighest = Color(0xFFE1DCD8), surfaceContainerLowest = Color.White,
    error = Color(0xFFBA1A1A),
)

/** One color per confidence category, used consistently in badges, charts and filters. */
fun categoryColor(c: ConfidenceCategory): Color = when (c) {
    ConfidenceCategory.VERIFIED_ORIGINAL -> Color(0xFF3DDC97)
    ConfidenceCategory.VALID_INCOMPLETE -> Color(0xFFFFB547)
    ConfidenceCategory.THUMBNAIL_CACHE -> Color(0xFF6CA8FF)
    ConfidenceCategory.UNVERIFIED_CANDIDATE -> Color(0xFFB39DDB)
    ConfidenceCategory.INVALID_CORRUPTED -> Color(0xFFFF5C6C)
}

private val Type = Typography(
    displaySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 40.sp, letterSpacing = (-0.5).sp),
    headlineSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, letterSpacing = 0.2.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 12.sp, letterSpacing = 0.3.sp),
    labelSmall = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, fontSize = 11.sp, letterSpacing = 0.2.sp),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp), extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun PhoenixTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) DarkScheme else LightScheme, typography = Type, shapes = AppShapes, content = content)
}
