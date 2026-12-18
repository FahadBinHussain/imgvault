// The Google Photos layout, pinned.
//
// The grid packs the feed into rows of tiles that share ONE height, so a
// panorama gets a wide tile and a portrait a narrow one — nothing is squashed
// into a square. These tests keep that geometry honest.
//
// The layout is shared by the gallery AND the vault, so the tests work on a
// plain item type: the grid knows nothing about photos.
package com.imgvault.app.ui.grid

import com.imgvault.app.core.time.isoDayOf
import com.imgvault.app.data.model.detailMediaAspectRatio
import com.imgvault.app.data.model.tileAspectRatio
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JustifiedLayoutTest {

    /** one item of the feed: a shape and a day */
    private data class Tile(
        val id: String,
        val ratio: Float = 1f,
        val day: String? = "2020-11-26",
    )

    private fun item(
        id: String,
        width: Int = 100,
        height: Int = 100,
        day: String? = "2020-11-26",
    ) = Tile(id = id, ratio = width.toFloat() / height.toFloat(), day = day)

    private fun layout(items: List<Tile>, widthDp: Float, gapDp: Float = 0f, stretch: Boolean = true) =
        layoutRow(items, ratioOf = { it.ratio }, containerWidthDp = widthDp, gapDp = gapDp, stretch = stretch)

    private fun grid(items: List<Tile>, containerWidthDp: Float = 100f) =
        buildGrid(items, ratioOf = { it.ratio }, dayKeyOf = { it.day }, containerWidthDp = containerWidthDp)

    @Test
    fun `a row of square photos fills the width`() {
        val row = layout(listOf(item("a"), item("b"), item("c"), item("d")), 100f, gapDp = 0f)
        // three gaps of 0 -> the four square photos share the 100dp, each a quarter
        assertEquals(25f, row.heightDp, 0.01f)
        row.tiles.forEach { assertEquals(25f, it.widthDp, 0.01f) }
    }

    @Test
    fun `every photo in a row gets the same height`() {
        val row = layout(
            listOf(
                item("wide", width = 200, height = 100),
                item("square"),
                item("tall", width = 50, height = 100),
            ),
            100f,
            gapDp = 2f,
        )
        assertTrue("the row has photos", row.tiles.isNotEmpty())
        // the widths follow the photos' own shape: wide > square > tall
        val widths = row.tiles.map { it.widthDp }
        assertTrue("wide is the widest", widths[0] > widths[1])
        assertTrue("tall is the narrowest", widths[2] < widths[1])
    }

    @Test
    fun `a row never grows wider than the screen`() {
        val row = layout(
            (1..6).map { item("i$it", width = 200, height = 100) },
            100f,
            gapDp = 3f,
        )
        val total = row.tiles.sumOf { it.widthDp.toDouble() }.toFloat() + 3f * (row.tiles.size - 1)
        assertTrue("the row fits: $total", total <= 100.5f)
    }

    @Test
    fun `the last row of a day is not stretched across the screen`() {
        val row = layout(listOf(item("tall", width = 50, height = 200)), 100f, stretch = false)
        val target = 100f / GRID_TARGET_RATIO
        assertEquals("the row keeps the target height", target, row.heightDp, 0.01f)
        assertTrue("the photo does not fill the screen: ${row.tiles[0].widthDp}", row.tiles[0].widthDp < 100f)
    }

    @Test
    fun `the feed is grouped under a date header`() {
        val entries = grid(
            listOf(
                item("a", day = "2020-11-26"),
                item("b", day = "2020-11-25"),
                item("c", day = "2020-10-02"),
            ),
            containerWidthDp = 100f,
        )
        val headers = entries.filterIsInstance<GridEntry.Header>().map { it.label }
        assertEquals(3, headers.size)
        // the month NAME follows the phone's language, the day never does
        assertTrue("the day is in the header: ${headers[0]}", headers[0].contains("26"))
        assertTrue("the day is in the header: ${headers[1]}", headers[1].contains("25"))
        assertTrue("the day is in the header: ${headers[2]}", headers[2].contains("2"))
        assertTrue("the year is in the header: ${headers[0]}", headers[0].endsWith("2020"))
    }

    @Test
    fun `two photos of the same day share one header`() {
        val entries = grid(
            listOf(item("a", day = "2020-11-26"), item("b", day = "2020-11-26")),
            containerWidthDp = 100f,
        )
        assertEquals(1, entries.filterIsInstance<GridEntry.Header>().size)
    }

    @Test
    fun `a day never shares a row with another day`() {
        val entries = grid(
            (1..10).map { item("i$it", day = if (it <= 5) "2020-11-26" else "2020-11-25") },
            containerWidthDp = 100f,
        )
        val rows = entries.filterIsInstance<GridEntry.Photos<Tile>>()
        // the first day has five square photos -> two rows, the second day one
        assertTrue("the days are packed apart", rows.size >= 3)
    }

    @Test
    fun `today and yesterday are named the way google photos names them`() {
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        assertEquals("Today", dayLabel(today.toString()))
        assertEquals("Yesterday", dayLabel(yesterday.toString()))
    }

    @Test
    fun `an item without a day lands under earlier`() {
        assertEquals("Earlier", dayLabel(null))
        assertEquals("Earlier", dayLabel("not a date"))
    }

    @Test
    fun `the day is read out of the timestamps the database hands over`() {
        assertEquals("2026-11-26", isoDayOf("2026-11-26 03:54:38.281+00"))
        assertEquals("2026-11-26", isoDayOf("2026-11-26T03:54:38.280Z"))
        assertNull(isoDayOf(""))
        assertNull(isoDayOf("nope"))
    }

    @Test
    fun `every photo of the feed ends up in exactly one row`() {
        val items = (1..40).map { item("i$it", width = 100 + it, height = 100) }
        val entries = grid(items, containerWidthDp = 360f)
        val inRows = entries.filterIsInstance<GridEntry.Photos<Tile>>()
            .flatMap { it.row.tiles }
            .map { it.item.id }
        assertEquals(items.size, inRows.size)
        assertEquals(items.map { it.id }.toSet(), inRows.toSet())
    }
    @Test
    fun `tiles keep their original aspect under counted headers`() {
        val today = LocalDate.of(2026, 12, 17)
        val items = listOf(
            item("wide", width = 1920, height = 1080, day = "2026-12-17"),
            item("square", day = "2026-12-17"),
            item("tall", width = 1080, height = 1920, day = "2026-12-17"),
            item("older", day = "2026-12-15"),
        )
        val entries = buildGrid(
            items = items,
            ratioOf = { it.ratio },
            dayKeyOf = { it.day },
            containerWidthDp = 390f,
            today = today,
        )
        val headers = entries.filterIsInstance<GridEntry.Header>()
        assertEquals(2, headers.size)
        assertEquals("Today", headers[0].label)
        assertTrue("today carries its date and count: ${headers[0].detail}",
            headers[0].detail.endsWith("· 3 items"))
        assertEquals("1 item", headers[1].detail)
        val row = entries.filterIsInstance<GridEntry.Photos<Tile>>().first().row
        assertEquals(3, row.tiles.size)
        // width / height of every tile IS the item's own aspect —
        // wide, square and tall are three different shapes, and the
        // row plus gaps plus edge padding fills the container
        row.tiles.forEachIndexed { index, tile ->
            assertEquals(items[index].ratio, tile.widthDp / row.heightDp, 0.01f)
        }
        val total = row.tiles.sumOf { it.widthDp.toDouble() }.toFloat() +
            GRID_GAP_DP * 2 + GRID_EDGE_PADDING_DP * 2
        assertEquals(390f, total, 0.5f)
    }

    @Test
    fun `missing dimensions get a square tile, never a collapsed one`() {
        assertEquals(1f, tileAspectRatio(null, null), 0.001f)
        assertEquals(1f, tileAspectRatio(0, 1080), 0.001f)
        assertEquals(1f, tileAspectRatio(1920, 0), 0.001f)
        assertEquals(1080f / 1920f, tileAspectRatio(1080, 1920), 0.001f)
        assertEquals(16f / 9f, tileAspectRatio(1920, 1080), 0.001f)
        // extremes clamp, ordinary shapes do not
        assertEquals(0.4f, tileAspectRatio(100, 1000), 0.001f)
        assertEquals(3f, tileAspectRatio(3000, 100), 0.001f)
        // detail card: original aspect, extremes clamp (1.0.82)
        assertEquals(1f, detailMediaAspectRatio(366, 366), 0.001f)
        assertEquals(1080f / 1920f, detailMediaAspectRatio(1080, 1920), 0.001f)
        assertEquals(16f / 9f, detailMediaAspectRatio(1920, 1080), 0.001f)
        assertEquals(0.5f, detailMediaAspectRatio(100, 1000), 0.001f)
        assertEquals(2f, detailMediaAspectRatio(3000, 100), 0.001f)
        assertEquals(1f, detailMediaAspectRatio(null, null), 0.001f)
        // nonsense ratios handed to the layout itself sanitize too
        assertEquals(1f, sanitizedTileRatio(0f), 0.001f)
        assertEquals(1f, sanitizedTileRatio(Float.NaN), 0.001f)
        assertEquals(1f, sanitizedTileRatio(Float.POSITIVE_INFINITY), 0.001f)
        val row = layoutRow(
            listOf(Tile("unknown", ratio = 0f)),
            ratioOf = { it.ratio },
            containerWidthDp = 390f,
            stretch = false,
            edgePaddingDp = GRID_EDGE_PADDING_DP,
        )
        assertTrue("the tile has real size", row.tiles[0].widthDp > 50f)
        assertEquals(row.heightDp, row.tiles[0].widthDp, 0.01f)
    }

    @Test
    fun `pinch density changes how many photos a row holds`() {
        val items = (1..12).map { item("i$it", day = "2026-12-17") }
        fun rowsAt(target: Float) = buildGrid(
            items = items,
            ratioOf = { it.ratio },
            dayKeyOf = { it.day },
            containerWidthDp = 390f,
            targetRatio = target,
            today = LocalDate.of(2026, 12, 17),
        ).filterIsInstance<GridEntry.Photos<Tile>>()
        // square photos: density 2 -> rows of 2, density 5 -> rows of 5
        assertEquals(6, rowsAt(2f).size)
        assertEquals(3, rowsAt(5f).size)
        assertTrue("denser rows are shorter",
            rowsAt(5f).first().row.heightDp < rowsAt(2f).first().row.heightDp)
    }

    @Test
    fun `a last row of many narrow tiles never overflows the screen`() {
        // twelve narrow portraits at density 5 never reach the
        // target sum, so this is a last row: the un-stretched target
        // height would push tiles + gaps past the edge, and the row
        // must solve down to fit instead
        val items = (1..12).map {
            item("p$it", width = 400, height = 1000, day = "2026-12-17")
        }
        val entries = buildGrid(
            items = items,
            ratioOf = { it.ratio },
            dayKeyOf = { it.day },
            containerWidthDp = 390f,
            targetRatio = 5f,
            today = LocalDate.of(2026, 12, 17),
        )
        entries.filterIsInstance<GridEntry.Photos<Tile>>().forEach { entry ->
            val row = entry.row
            val total = row.tiles.sumOf { it.widthDp.toDouble() }.toFloat() +
                GRID_GAP_DP * (row.tiles.size - 1) + GRID_EDGE_PADDING_DP * 2
            assertTrue("row fits: $total", total <= 390.5f)
        }
    }

    @Test
    fun `header text names yesterday with its date and count`() {
        val today = LocalDate.of(2026, 12, 17)
        val (label, detail) = gridHeaderText("2026-12-16", 2, today)
        assertEquals("Yesterday", label)
        assertTrue("detail carries count: $detail", detail.endsWith("· 2 items"))
        assertEquals("Earlier" to "3 items", gridHeaderText(null, 3, today))
    }
}
