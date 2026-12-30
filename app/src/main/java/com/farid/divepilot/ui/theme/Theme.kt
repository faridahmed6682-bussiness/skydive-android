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

// Freedive-style Dark Plum Palette (static — dynamic color disabled so STOP stays bright red)
val CockpitBg = Color(0xFF251E2B)
val CockpitSurface = Color(0xFF3B2F40)
val CockpitSurfaceHigh = Color(0xFF45364B)
val CockpitBorder = Color(0xFF5F495C)

// Soft pink accent (#FFB2C9) with dark ink text on filled pink buttons
val PilotCyan = Color(0xFFFFB2C9)
val PilotCyanDim = Color(0xFFE091AA)
val PilotEmerald = Color(0xFF89DFC4)
val PilotAmber = Color(0xFFF6C177)
val PilotCoral = Color(0xFFE53935)
val PilotStopRed = Color(0xFFDC2626)
val PilotInk = Color(0xFFF8F1F5)
val PilotMuted = Color(0xFFD9C8D2)
val PilotOnAccent = Color(0xFF251E2B)

private val DivePilotDarkColors = darkColorScheme(
    primary = PilotCyan,
    onPrimary = PilotOnAccent,
    primaryContainer = Color(0xFF51384B),
    onPrimaryContainer = Color(0xFFFFD9E5),
    secondary = PilotEmerald,
    onSecondary = Color(0xFF102A22),
    secondaryContainer = Color(0xFF24433B),
    onSecondaryContainer = Color(0xFFCFF7E8),
    tertiary = PilotAmber,
    onTertiary = Color(0xFF2E1F08),
    error = PilotStopRed,
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFF5B1B22),
    onErrorContainer = Color(0xFFFFDAD6),
    background = CockpitBg,
    onBackground = PilotInk,
    surface = CockpitSurface,
    onSurface = PilotInk,
    surfaceVariant = CockpitSurfaceHigh,
    onSurfaceVariant = PilotMuted,
    outline = CockpitBorder,
    outlineVariant = Color(0xFF4B3B4E)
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

// Large rounded corners matching Freedive style (cards/buttons ~22dp, composer ~30dp)
val DivePilotShapes = Shapes(
    small = RoundedCornerShape(16.dp),
    medium = RoundedCornerShape(22.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(30.dp)
)

@Composable
fun DivePilotTheme(content: @Composable () -> Unit) {
    // Dynamic color intentionally disabled so wallpaper never shifts STOP red or accent contrast.
    MaterialTheme(
        colorScheme = DivePilotDarkColors,
        typography = DivePilotTypography,
        shapes = DivePilotShapes,
        content = content
    )
}
