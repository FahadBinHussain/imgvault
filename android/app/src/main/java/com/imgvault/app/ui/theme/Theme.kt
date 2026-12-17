package com.imgvault.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * The brand theme from the approved gallery mockup (1.0.62): a fixed
 * deep-purple dark scheme built around the launcher bolt's #370278,
 * replacing the Material dynamic colours (the brown wallpaper tint).
 * Fixed on purpose — the app looks like ImgVault on every phone, and
 * the gallery, vault, queue and settings all share the one palette.
 */
object BrandColors {
    val DeepPurple = Color(0xFF370278)
    val Violet = Color(0xFF5B21B6)
    val Accent = Color(0xFF8B5CF6)
    val AccentSoft = Color(0xFFC4B5FD)
    val Background = Color(0xFF12081F)
    val BackgroundDeep = Color(0xFF0F0719)
    val HeaderGlow = Color(0xFF180B2B)
    val Surface = Color(0xFF1E1034)
    val SurfaceVariant = Color(0xFF2A1747)
    val OnBackground = Color(0xFFF6F1FF)
    val Muted = Color(0xFFB7A6D9)
    val Faint = Color(0xFF8F7AB8)
    val Outline = Color(0xFF3D2C5C)
    val ChipSelected = Color(0xFFEDE7FF)
    val ChipSelectedText = Color(0xFF2A0A52)
    val ChipSelectedCount = Color(0xFF6D28D9)
    val Dot = Color(0xFFF472B6)
}

private val BrandDarkColors = darkColorScheme(
    primary = BrandColors.Accent,
    onPrimary = Color.White,
    primaryContainer = BrandColors.DeepPurple,
    onPrimaryContainer = Color.White,
    secondary = BrandColors.AccentSoft,
    onSecondary = BrandColors.ChipSelectedText,
    secondaryContainer = BrandColors.SurfaceVariant,
    onSecondaryContainer = Color(0xFFE9DEFC),
    tertiary = BrandColors.Dot,
    onTertiary = Color(0xFF3B0A24),
    background = BrandColors.Background,
    onBackground = BrandColors.OnBackground,
    surface = BrandColors.Surface,
    onSurface = BrandColors.OnBackground,
    surfaceVariant = BrandColors.SurfaceVariant,
    onSurfaceVariant = BrandColors.Muted,
    outline = BrandColors.Outline,
    outlineVariant = Color(0xFF2C1D47),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFEE2E2),
    scrim = Color(0xFF0C0518),
)

private val BrandTypography = Typography(
    headlineSmall = TextStyle(fontSize = 23.sp, fontWeight = FontWeight.Bold, lineHeight = 26.sp),
    titleMedium = TextStyle(fontSize = 16.5.sp, fontWeight = FontWeight.Bold, lineHeight = 21.sp),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 17.sp),
    labelMedium = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp),
    labelSmall = TextStyle(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, lineHeight = 15.sp),
)

@Composable
fun ImgVaultTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = BrandDarkColors,
        typography = BrandTypography,
        content = content,
    )
}
