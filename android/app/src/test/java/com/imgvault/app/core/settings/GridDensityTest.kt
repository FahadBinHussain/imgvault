package com.imgvault.app.core.settings

import com.imgvault.app.data.cache.AppCache
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Parity #21: the pinch density persists as one value shared by
 * gallery and vault; the read path normalizes anything the store
 * could hold, and the density→columns mapping is the grid's own.
 */
class GridDensityTest {

    @Test
    fun `never-written or unparsable density reads as the default`() {
        assertEquals(1f, AppSettings.normalizeGridDensity(null))
        assertEquals(1f, AppSettings.normalizeGridDensity(Float.NaN))
        assertEquals(1f, AppSettings.normalizeGridDensity(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `stored density clamps into the pinch bounds`() {
        assertEquals(AppSettings.GRID_DENSITY_MIN, AppSettings.normalizeGridDensity(0.1f))
        assertEquals(AppSettings.GRID_DENSITY_MAX, AppSettings.normalizeGridDensity(9f))
        assertEquals(1.25f, AppSettings.normalizeGridDensity(1.25f))
    }

    @Test
    fun `density maps to photos per row like the grid always did`() {
        assertEquals(3, AppSettings.gridColumnsFor(1f))
        assertEquals(5, AppSettings.gridColumnsFor(AppSettings.GRID_DENSITY_MIN))
        assertEquals(2, AppSettings.gridColumnsFor(AppSettings.GRID_DENSITY_MAX))
        // garbage in still maps somewhere sane, never 0 columns
        assertEquals(3, AppSettings.gridColumnsFor(Float.NaN))
    }

    @Test
    fun `cache bytes format in human units`() {
        assertEquals("0 B", AppCache.formatBytes(0))
        assertEquals("512 B", AppCache.formatBytes(512))
        assertEquals("1.5 KB", AppCache.formatBytes(1536))
        assertEquals("2.0 MB", AppCache.formatBytes(2 * 1024 * 1024))
        assertEquals("1.0 GB", AppCache.formatBytes(1024L * 1024 * 1024))
    }

    @Test
    fun `feed layout reads back grid unless list was stored`() {
        // parity #19: justified grid is the default, list only when chosen
        assertEquals(AppSettings.FEED_LAYOUT_GRID, AppSettings.normalizeFeedLayout(null))
        assertEquals(AppSettings.FEED_LAYOUT_GRID, AppSettings.normalizeFeedLayout(""))
        assertEquals(AppSettings.FEED_LAYOUT_GRID, AppSettings.normalizeFeedLayout("mosaic"))
        assertEquals(AppSettings.FEED_LAYOUT_LIST, AppSettings.normalizeFeedLayout("list"))
        assertEquals(AppSettings.FEED_LAYOUT_LIST, AppSettings.normalizeFeedLayout(" List "))
    }
}
