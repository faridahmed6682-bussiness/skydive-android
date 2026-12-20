package com.farid.divepilot.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.farid.divepilot.R

// Deep Ocean Cockpit Dark Palette
val CockpitBg = Color(0xFF070D18)
val CockpitSurface = Color(0xFF0E1729)
val CockpitSurfaceHigh = Color(0xFF152238)
val CockpitBorder = Color(0xFF1F304D)

val PilotCyan = Color(0xFF22D3EE)
val PilotCyanDim = Color(0xFF0891B2)
val PilotEmerald = Color(0xFF34D399)
val PilotAmber = Color(0xFFFBBF24)
val PilotCoral = Color(0xFFFB7185)
val PilotInk = Color(0xFFF1F5F9)
val PilotMuted = Color(0xFF94A3B8)

private val DivePilotDarkColors = darkColorScheme(
    primary = PilotCyan,
    onPrimary = Color(0xFF03232C),
    primaryContainer = Color(0xFF0C3547),
    onPrimaryContainer = Color(0xFFCFFAFE),
    secondary = PilotEmerald,
    onSecondary = Color(0xFF042F2E),
    secondaryContainer = Color(0xFF0B3B31),
    onSecondaryContainer = Color(0xFFD1FAE5),
    tertiary = PilotAmber,
    onTertiary = Color(0xFF3B2200),
    error = PilotCoral,
    onError = Color(0xFF3D0A17),
    errorContainer = Color(0xFF4C1121),
    onErrorContainer = Color(0xFFFFE4E6),
    background = CockpitBg,
    onBackground = PilotInk,
    surface = CockpitSurface,
    onSurface = PilotInk,
    surfaceVariant = CockpitSurfaceHigh,
    onSurfaceVariant = PilotMuted,
    outline = CockpitBorder,
    outlineVariant = Color(0xFF18263D)
)

val DisplayFont = FontFamily(Font(R.font.space_grotesk, FontWeight.Normal))
val BengaliBodyFont = FontFamily(Font(R.font.noto_sans_bengali, FontWeight.Normal))
val MonoFont = FontFamily(Font(R.font.jetbrains_mono, FontWeight.Normal))

val DivePilotTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = DisplayFont,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.5).sp
    ),
    headlineSmall = TextStyle(
        fontFamily = BengaliBodyFont,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 28.sp
    ),
    titleMedium = TextStyle(
        fontFamily = BengaliBodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontFamily = BengaliBodyFont,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = BengaliBodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = BengaliBodyFont,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp
    ),
    labelLarge = TextStyle(
        fontFamily = BengaliBodyFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp
    ),
    labelSmall = TextStyle(
        fontFamily = MonoFont,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp
    )
)

val DivePilotShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun DivePilotTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DivePilotDarkColors,
        typography = DivePilotTypography,
        shapes = DivePilotShapes,
        content = content
    )
}
