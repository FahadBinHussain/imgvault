package com.imgvault.app.ui.theme

import android.app.Activity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * App themes (1.0.90): the brand deep-purple dark scheme from the
 * approved gallery mockup (1.0.62, built around the launcher bolt's
 * #370278) stays the DEFAULT — named "ImgVault" in the picker — and
 * every official daisyUI theme (see [DaisyThemes]) is selectable in
 * Settings → Appearance at his order.
 *
 * How recoloring reaches every surface: screens read [BrandColors]
 * tokens, and those tokens are getters over [ThemeState.palette], a
 * Compose snapshot state. Picking a theme swaps the palette and every
 * composition that read a token recomposes in the new colours — no
 * screen carries its own copy of the palette. The Material
 * [ColorScheme] is derived from the same palette, so Material
 * components (dialogs, menus, switches, text fields) follow too.
 *
 * Media overlays (badges/scrims drawn ON photos and video) keep
 * fixed white-on-dark colours on purpose — they sit on the media,
 * not on the theme, exactly like Google Photos.
 */

/** every colour token a screen may read; one instance per theme */
data class AppPalette(
    val deepPurple: Color,
    val violet: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val background: Color,
    val backgroundDeep: Color,
    val headerGlow: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val onBackground: Color,
    val muted: Color,
    val faint: Color,
    val outline: Color,
    val chipSelected: Color,
    val chipSelectedText: Color,
    val chipSelectedCount: Color,
    val dot: Color,
    val error: Color,
    val onError: Color,
    val errorContainer: Color,
    val onErrorContainer: Color,
    val success: Color,
    val warning: Color,
    val info: Color,
    val isDark: Boolean,
)

/** the brand palette, byte-identical to the pre-theme app */
val BrandPalette = AppPalette(
    deepPurple = Color(0xFF370278),
    violet = Color(0xFF5B21B6),
    accent = Color(0xFF8B5CF6),
    onAccent = Color.White,
    accentSoft = Color(0xFFC4B5FD),
    background = Color(0xFF12081F),
    backgroundDeep = Color(0xFF0F0719),
    headerGlow = Color(0xFF180B2B),
    surface = Color(0xFF1E1034),
    surfaceVariant = Color(0xFF2A1747),
    onBackground = Color(0xFFF6F1FF),
    muted = Color(0xFFB7A6D9),
    faint = Color(0xFF8F7AB8),
    outline = Color(0xFF3D2C5C),
    chipSelected = Color(0xFFEDE7FF),
    chipSelectedText = Color(0xFF2A0A52),
    chipSelectedCount = Color(0xFF6D28D9),
    dot = Color(0xFFF472B6),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF7F1D1D),
    onErrorContainer = Color(0xFFFEE2E2),
    success = Color(0xFF6EE7A8),
    warning = Color(0xFFFBBF24),
    info = Color(0xFF7DD3FC),
    isDark = true,
)

/**
 * Map one daisyUI palette onto the app tokens. daisyUI roles:
 * base-100 page, base-200 raised, base-300 deeper/border,
 * base-content text, primary/secondary/accent brand roles,
 * neutral, and info/success/warning/error with their -content
 * partners. Muted/faint text is base-content blended toward the
 * page — daisyUI has no muted role, and a blend keeps every theme's
 * own hue instead of inventing a grey.
 */
fun DaisyTheme.toAppPalette(): AppPalette {
    val p = palette
    return AppPalette(
        deepPurple = lerp(p.primary, p.base100, 0.45f),
        violet = p.primary,
        accent = p.primary,
        onAccent = p.primaryContent,
        accentSoft = lerp(p.primary, p.baseContent, 0.35f),
        background = p.base100,
        backgroundDeep = p.base200,
        headerGlow = lerp(p.primary, p.base100, 0.82f),
        surface = p.base200,
        surfaceVariant = p.base300,
        onBackground = p.baseContent,
        muted = lerp(p.baseContent, p.base100, 0.32f),
        faint = lerp(p.baseContent, p.base100, 0.52f),
        outline = lerp(p.base300, p.baseContent, 0.18f),
        chipSelected = p.primary,
        chipSelectedText = p.primaryContent,
        chipSelectedCount = lerp(p.primaryContent, p.primary, 0.35f),
        dot = p.accent,
        error = p.error,
        onError = p.errorContent,
        errorContainer = lerp(p.error, p.base100, 0.72f),
        onErrorContainer = lerp(p.error, p.baseContent, 0.35f),
        success = p.success,
        warning = p.warning,
        info = p.info,
        isDark = isDark,
    )
}

/** the picker's first entry: the brand theme, id stored like any other */
const val THEME_ID_IMGVAULT = "imgvault"

/** every selectable theme id: brand first, then the 35 daisyUI ids */
val ThemeIds: List<String> = listOf(THEME_ID_IMGVAULT) + DaisyThemes.map { it.id }

/** display name for a stored theme id; unknown ids read as the brand */
fun themeLabel(themeId: String): String =
    if (themeId == THEME_ID_IMGVAULT) {
        "ImgVault"
    } else {
        DaisyThemes.firstOrNull { it.id == themeId }?.label ?: "ImgVault"
    }

/**
 * A stored theme id, read back valid: only a known id survives,
 * anything else (never written, a future theme this build lacks)
 * reads as the brand default. The write path stores picker ids only.
 */
fun normalizeThemeId(value: String?): String =
    if (value != null && value in ThemeIds) value else THEME_ID_IMGVAULT

/** the palette a theme id resolves to */
fun paletteForTheme(themeId: String): AppPalette =
    DaisyThemes.firstOrNull { it.id == themeId }?.toAppPalette() ?: BrandPalette

/**
 * The live theme. [apply] is called from the settings flow (launch
 * restore + picker tap); reads inside composition subscribe to the
 * snapshot state, so a swap recolors the whole app instantly.
 */
object ThemeState {
    var themeId: String by mutableStateOf(THEME_ID_IMGVAULT)
        private set
    var palette: AppPalette by mutableStateOf(BrandPalette)
        private set

    fun apply(themeId: String) {
        val normalized = normalizeThemeId(themeId)
        if (normalized == this.themeId) return
        this.themeId = normalized
        palette = paletteForTheme(normalized)
    }
}

/**
 * The token surface every screen reads. Getters over the live
 * palette — the names are the pre-theme brand names, kept so the
 * 300+ existing reads recolor without a rewrite.
 */
object BrandColors {
    val DeepPurple: Color get() = ThemeState.palette.deepPurple
    val Violet: Color get() = ThemeState.palette.violet
    val Accent: Color get() = ThemeState.palette.accent
    val OnAccent: Color get() = ThemeState.palette.onAccent
    val AccentSoft: Color get() = ThemeState.palette.accentSoft
    val Background: Color get() = ThemeState.palette.background
    val BackgroundDeep: Color get() = ThemeState.palette.backgroundDeep
    val HeaderGlow: Color get() = ThemeState.palette.headerGlow
    val Surface: Color get() = ThemeState.palette.surface
    val SurfaceVariant: Color get() = ThemeState.palette.surfaceVariant
    val OnBackground: Color get() = ThemeState.palette.onBackground
    val Muted: Color get() = ThemeState.palette.muted
    val Faint: Color get() = ThemeState.palette.faint
    val Outline: Color get() = ThemeState.palette.outline
    val ChipSelected: Color get() = ThemeState.palette.chipSelected
    val ChipSelectedText: Color get() = ThemeState.palette.chipSelectedText
    val ChipSelectedCount: Color get() = ThemeState.palette.chipSelectedCount
    val Dot: Color get() = ThemeState.palette.dot
    val Error: Color get() = ThemeState.palette.error
    val OnError: Color get() = ThemeState.palette.onError
    val ErrorContainer: Color get() = ThemeState.palette.errorContainer
    val OnErrorContainer: Color get() = ThemeState.palette.onErrorContainer
    val Success: Color get() = ThemeState.palette.success
    val Warning: Color get() = ThemeState.palette.warning
    val Info: Color get() = ThemeState.palette.info
    val IsDark: Boolean get() = ThemeState.palette.isDark
}

/** Material scheme derived from the live palette, light or dark */
fun colorSchemeFor(palette: AppPalette): ColorScheme {
    val base = if (palette.isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = palette.accent,
        onPrimary = palette.onAccent,
        primaryContainer = palette.deepPurple,
        onPrimaryContainer = if (palette.isDark) {
            Color.White
        } else {
            palette.onBackground
        },
        secondary = palette.accentSoft,
        onSecondary = palette.chipSelectedText,
        secondaryContainer = palette.surfaceVariant,
        onSecondaryContainer = palette.onBackground,
        tertiary = palette.dot,
        onTertiary = palette.onAccent,
        background = palette.background,
        onBackground = palette.onBackground,
        surface = palette.surface,
        onSurface = palette.onBackground,
        surfaceVariant = palette.surfaceVariant,
        onSurfaceVariant = palette.muted,
        outline = palette.outline,
        outlineVariant = palette.surfaceVariant,
        error = palette.error,
        onError = palette.onError,
        errorContainer = palette.errorContainer,
        onErrorContainer = palette.onErrorContainer,
        scrim = Color(0xFF0C0518),
    )
}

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
    val palette = ThemeState.palette
    // status/nav bar icons follow the theme: dark icons on light
    // themes, light icons on dark ones — never white-on-white
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !palette.isDark
        controller.isAppearanceLightNavigationBars = !palette.isDark
    }
    MaterialTheme(
        colorScheme = colorSchemeFor(palette),
        typography = BrandTypography,
        content = content,
    )
}
