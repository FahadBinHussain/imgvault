package com.imgvault.app.ui.grid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity #18: the date rail's fraction/index/stop mapping. */
class TimelineRailTest {

    private val entries: List<GridEntry<String>> = listOf(
        GridEntry.Header("Today", "Thu, Dec 17 · 2 items", "2026-12-17"),
        GridEntry.Photos(GridRow(listOf(GridTile("a", 100f)), 100f)),
        GridEntry.Header("Tuesday, December 15", "3 items", "2026-12-15"),
        GridEntry.Photos(GridRow(listOf(GridTile("b", 100f)), 100f)),
        GridEntry.Photos(GridRow(listOf(GridTile("c", 100f)), 100f)),
    )

    @Test
    fun `stops come from the headers in feed order`() {
        val stops = dateStopsOf(entries)
        assertEquals(listOf(0, 2), stops.map { it.entryIndex })
        assertEquals("Today", stops[0].label)
    }

    @Test
    fun `fraction and index round-trip the ends`() {
        assertEquals(0f, railFractionForIndex(0, 101))
        assertEquals(1f, railFractionForIndex(100, 101))
        assertEquals(0.5f, railFractionForIndex(50, 101))
        assertEquals(0, railIndexForFraction(0f, 101))
        assertEquals(100, railIndexForFraction(1f, 101))
        assertEquals(50, railIndexForFraction(0.5f, 101))
        // out-of-range input clamps, never escapes the feed
        assertEquals(0, railIndexForFraction(-2f, 101))
        assertEquals(100, railIndexForFraction(9f, 101))
        assertEquals(0f, railFractionForIndex(5, 1))
    }

    @Test
    fun `an entry belongs to the last stop at or before it`() {
        val stops = dateStopsOf(entries)
        assertEquals("Today", dateStopAt(stops, 1)?.label)
        assertEquals("Tuesday, December 15", dateStopAt(stops, 4)?.label)
        assertNull(dateStopAt(emptyList(), 3))
    }

    @Test
    fun `bubble text carries label and detail`() {
        assertEquals(
            "Today · Thu, Dec 17 · 2 items",
            dateBubbleText(DateStop(0, "Today", "Thu, Dec 17 · 2 items")),
        )
        assertEquals("Earlier", dateBubbleText(DateStop(0, "Earlier")))
    }

    @Test
    fun `rail only shows when there is somewhere to scrub`() {
        assertFalse(shouldShowDateRail(listOf(DateStop(0, "Today")), 100))
        assertFalse(shouldShowDateRail(dateStopsOf(entries), 5))
        assertTrue(shouldShowDateRail(dateStopsOf(entries), 40))
    }

    @Test
    fun `list entries group under counted headers`() {
        val items = listOf("a" to "2026-12-17", "b" to "2026-12-17", "c" to "2026-12-15")
        val built = buildListEntries(
            items,
            dayKeyOf = { it.second },
            today = java.time.LocalDate.of(2026, 12, 17),
        )
        assertEquals(5, built.size)
        val stops = dateStopsOf(built)
        assertEquals(listOf(0, 3), stops.map { it.entryIndex })
        assertTrue(stops[0].detail.contains("2 items"))
    }
}
