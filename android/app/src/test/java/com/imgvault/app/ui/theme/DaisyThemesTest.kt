package com.imgvault.app.ui.theme

import androidx.compose.ui.graphics.Color
import com.imgvault.app.core.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * daisyUI theme port (1.0.90): all 35 built-in themes from daisyUI
 * 5.8.3, brand default untouched, stored ids normalize safely.
 */
class DaisyThemesTest {

    @Test
    fun `all 35 daisyui themes present in documented order`() {
        assertEquals(35, DaisyThemes.size)
        assertEquals(
            listOf(
                "light", "dark", "cupcake", "bumblebee", "emerald",
                "corporate", "synthwave", "retro", "cyberpunk",
                "valentine", "halloween", "garden", "forest", "aqua",
                "lofi", "pastel", "fantasy", "wireframe", "black",
                "luxury", "dracula", "cmyk", "autumn", "business",
                "acid", "lemonade", "night", "coffee", "winter", "dim",
                "nord", "sunset", "caramellatte", "abyss", "silk",
            ),
            DaisyThemes.map { it.id },
        )
        assertEquals(35, DaisyThemes.map { it.id }.toSet().size)
        // color-scheme split in the 5.8.3 theme files: 14 dark, 21 light
        assertEquals(14, DaisyThemes.count { it.isDark })
    }

    @Test
    fun `oklch conversion spot checks against source values`() {
        val light = DaisyThemes.first { it.id == "light" }
        // light.css: base-100 oklch(100% 0 0), primary oklch(45% 0.24 277.023)
        assertEquals(Color(0xFFFFFFFF), light.palette.base100)
        assertEquals(Color(0xFF422AD5), light.palette.primary)
        assertFalse(light.isDark)
        val synthwave = DaisyThemes.first { it.id == "synthwave" }
        // synthwave.css: base-100 oklch(15% 0.09 281.288), color-scheme dark
        assertEquals(Color(0xFF09002F), synthwave.palette.base100)
        assertTrue(synthwave.isDark)
        val dark = DaisyThemes.first { it.id == "dark" }
        assertEquals(Color(0xFF1D232A), dark.palette.base100)
    }

    @Test
    fun `brand is the default and byte-identical to pre-theme app`() {
        assertEquals(THEME_ID_IMGVAULT, normalizeThemeId(null))
        assertEquals(THEME_ID_IMGVAULT, normalizeThemeId("no-such-theme"))
        assertEquals("synthwave", normalizeThemeId("synthwave"))
        assertEquals(36, ThemeIds.size)
        assertEquals(THEME_ID_IMGVAULT, ThemeIds.first())
        assertEquals(Color(0xFF370278), BrandPalette.deepPurple)
        assertEquals(Color(0xFF12081F), BrandPalette.background)
        assertEquals(BrandPalette, paletteForTheme(THEME_ID_IMGVAULT))
        assertEquals(BrandPalette, paletteForTheme("no-such-theme"))
        // settings default id and theme id are the same stored string
        assertEquals(THEME_ID_IMGVAULT, AppSettings.THEME_IMGVAULT)
        assertEquals(THEME_ID_IMGVAULT, AppSettings().themeId)
    }

    @Test
    fun `daisy mapping carries roles onto app tokens`() {
        val palette = paletteForTheme("cupcake")
        val cupcake = DaisyThemes.first { it.id == "cupcake" }.palette
        assertEquals(cupcake.base100, palette.background)
        assertEquals(cupcake.baseContent, palette.onBackground)
        assertEquals(cupcake.primary, palette.accent)
        assertEquals(cupcake.primaryContent, palette.onAccent)
        assertEquals(cupcake.error, palette.error)
        assertFalse(palette.isDark)
        assertEquals("Cupcake", themeLabel("cupcake"))
        assertEquals("ImgVault", themeLabel(THEME_ID_IMGVAULT))
    }
}
