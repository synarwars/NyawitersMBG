package dev.nyawit.mbg.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Dark graphite and metallic silver palette.
val BgDark = Color(0xFF090A0C)
val SurfaceDark = Color(0xFF17191D)
val SurfaceVariantDark = Color(0xFF262A30)

val PrimaryNeon = Color(0xFFC5CBD3)
val PrimaryBlue = Color(0xFF777F89)
val AccentPurple = Color(0xFF9299A3)

val SuccessGreen = Color(0xFF55C58A)
val WarningOrange = Color(0xFFFFB74D)
val ErrorRed = Color(0xFFFF6262)

val TextPrimary = Color(0xFFF1F2F4)
val TextSecondary = Color(0xFFA0A6AE)
val TraySilver = Color(0xFF737B85)

private val DarkColorScheme = darkColorScheme(
    primary = PrimaryNeon,
    onPrimary = Color(0xFF111317),
    primaryContainer = PrimaryBlue,
    onPrimaryContainer = Color.White,
    secondary = TraySilver,
    onSecondary = Color.White,
    background = BgDark,
    onBackground = TextPrimary,
    surface = SurfaceDark,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = TextSecondary,
    error = ErrorRed,
    onError = Color.Black
)

@Composable
fun NyawitersMBGTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = Typography(),
        content = content
    )
}
