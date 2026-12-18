package com.imgvault.app.ui.grid

import com.imgvault.app.core.time.parseIsoDay
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * The Google Photos layout — the geometry, shared by every feed in the app.
 *
 * Google Photos does NOT put every photo into a square: it packs a row of
 * photos that all share ONE height, and every photo keeps its own shape inside
 * that height (the crop is horizontal, the photo is never squashed). The rows
 * fill the screen edge to edge, the photos have small rounded corners, and the
 * feed is grouped under a date header.
 *
 * This file is the pure geometry of that layout — no Compose, so it can be
 * pinned by unit tests. The screen draws what this returns.
 *
 * The layout knows NOTHING about photos: it works on any item, as long as the
 * caller says how wide each item is and which day it belongs to. That is what
 * lets the gallery and the vault share the very same grid.
 */

/** one tile in a row */
data class GridTile<out T>(
    val item: T,
    val widthDp: Float,
)

/** a row of tiles that share one height */
data class GridRow<out T>(
    val tiles: List<GridTile<T>>,
    val heightDp: Float,
)

/** the feed is a list of date headers and tile rows */
sealed interface GridEntry<out T> {
    data class Header(
        val label: String,
        val detail: String = "",
        /** ISO day ("2026-11-26"), null when unknown — the timeline rail's stop */
        val dayKey: String? = null,
    ) : GridEntry<Nothing>
    data class Photos<T>(val row: GridRow<T>) : GridEntry<T>
}

/** the gaps between tiles */
const val GRID_GAP_DP = 4f

/** the default pinch density: about three photos per row */
const val GRID_COLUMNS = 3

/** horizontal room the feed leaves at both edges */
const val GRID_EDGE_PADDING_DP = 14f

/** how many screen widths of photos a full row holds by default */
const val GRID_TARGET_RATIO = 3f

/**
 * A ratio the layout can trust. Stored dimensions can be missing or
 * nonsense; those items get a square tile instead of collapsing the
 * row, and a real ratio is only clamped at extremes no feed row can
 * hold (a 1:10 strip, a 10:1 banner) — ordinary portrait, landscape
 * and panorama shapes keep their original aspect.
 */
fun sanitizedTileRatio(ratio: Float): Float =
    if (ratio.isFinite() && ratio > 0f) ratio.coerceIn(0.4f, 3f) else 1f

/**
 * Pack the feed into justified rows under counted date headers.
 *
 * A row keeps filling until its items' aspect ratios add up to
 * [targetRatio] (the pinch density: about that many photos per row),
 * then the row is closed and solved to fill the width exactly. Every
 * item keeps its ORIGINAL aspect — a portrait gets a narrow tile, a
 * panorama a wide one, nothing is cropped into a square (the 1.0.62
 * uniform grid did that; the user rejected it the same week).
 *
 * A day never shares a row with another day — the date header, with
 * the day's item count, sits between them.
 *
 * @param ratioOf how wide the item is compared to its height, from
 *   its stored width/height; missing dimensions arrive as 1f
 * @param dayKeyOf the day the item belongs to ("2026-11-26"), null when unknown
 */
fun <T> buildGrid(
    items: List<T>,
    ratioOf: (T) -> Float,
    dayKeyOf: (T) -> String?,
    containerWidthDp: Float,
    gapDp: Float = GRID_GAP_DP,
    targetRatio: Float = GRID_TARGET_RATIO,
    edgePaddingDp: Float = GRID_EDGE_PADDING_DP,
    today: LocalDate = LocalDate.now(),
): List<GridEntry<T>> {
    val entries = mutableListOf<GridEntry<T>>()
    val target = targetRatio.coerceIn(1f, 8f)
    var index = 0
    while (index < items.size) {
        val dayKey = dayKeyOf(items[index])
        val label = dayLabel(dayKey, today)
        var end = index
        while (end < items.size && dayLabel(dayKeyOf(items[end]), today) == label) end++
        val dayItems = items.subList(index, end)
        val (headerLabel, headerDetail) = gridHeaderText(dayKey, dayItems.size, today)
        entries += GridEntry.Header(headerLabel, headerDetail, dayKey)
        var dayIndex = 0
        while (dayIndex < dayItems.size) {
            val rowItems = mutableListOf<T>()
            var sum = 0f
            var closedByTarget = false
            while (dayIndex < dayItems.size) {
                val item = dayItems[dayIndex]
                rowItems += item
                sum += sanitizedTileRatio(ratioOf(item))
                dayIndex++
                if (sum >= target) {
                    closedByTarget = true
                    break
                }
            }
            entries += GridEntry.Photos(
                layoutRow(
                    rowItems,
                    ratioOf,
                    containerWidthDp,
                    gapDp,
                    target,
                    stretch = closedByTarget,
                    edgePaddingDp = edgePaddingDp,
                ),
            )
        }
        index = end
    }
    return entries
}

/**
 * Give one row its shape.
 *
 * A full row ([stretch] = true) is solved so it fills the width exactly: the
 * height is the usable width divided by the sum of the items' aspect ratios,
 * and every item is that times as wide as it is high. That is what makes all
 * the items in a row the same height while keeping their own shape.
 *
 * The last row of a day is NOT stretched — it keeps the target height and
 * stays left, so a single item never balloons across the whole screen.
 */
fun <T> layoutRow(
    rowItems: List<T>,
    ratioOf: (T) -> Float,
    containerWidthDp: Float,
    gapDp: Float = GRID_GAP_DP,
    targetRatio: Float = GRID_TARGET_RATIO,
    stretch: Boolean = true,
    edgePaddingDp: Float = 0f,
): GridRow<T> {
    if (rowItems.isEmpty()) return GridRow(emptyList(), 0f)
    if (containerWidthDp <= 0f) {
        return GridRow(rowItems.map { GridTile(it, 0f) }, 0f)
    }

    val ratios = rowItems.map { sanitizedTileRatio(ratioOf(it)) }
    val gaps = gapDp * (rowItems.size - 1)
    val usable = (containerWidthDp - edgePaddingDp * 2 - gaps).coerceAtLeast(0f)
    val sum = ratios.sum().coerceAtLeast(0.01f)
    val targetHeight = (containerWidthDp - edgePaddingDp * 2) /
        targetRatio.coerceAtLeast(0.1f)

    // A full row is solved to fill the width exactly. The last row
    // of a day keeps the target height and stays left — but never so
    // tall that its tiles plus gaps overflow the screen (a row of
    // many narrow portraits at a high pinch density would).
    val height = if (stretch) {
        usable / sum
    } else {
        minOf(targetHeight, usable / sum)
    }
    val widths = ratios.map { it * height }

    return GridRow(
        tiles = rowItems.mapIndexed { index, item -> GridTile(item, widths[index]) },
        heightDp = height,
    )
}

/**
 * The date header an item belongs under.
 *
 * "Today" and "Yesterday" first, then the weekday, the month and the day —
 * and the year only when it is not the current one. The same words Google
 * Photos uses.
 *
 * @param dayKey the ISO day ("2026-11-26"), null when it is unknown
 */
fun dayLabel(dayKey: String?, today: LocalDate = LocalDate.now()): String {
    val date = parseIsoDay(dayKey) ?: return "Earlier"
    if (date == today) return "Today"
    if (date == today.minusDays(1)) return "Yesterday"
    val weekday = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
    val month = date.month.getDisplayName(TextStyle.FULL, Locale.getDefault())
    return if (date.year == today.year) {
        "$weekday, $month ${date.dayOfMonth}"
    } else {
        "$weekday, $month ${date.dayOfMonth}, ${date.year}"
    }
}

/**
 * The date header's two parts, the mockup's way: "Today" with
 * "Thu, Dec 17 · 6 items" beside it, older days spelled out
 * ("Tuesday, December 15") with just the count. One item is "1 item",
 * never "1 items".
 */
fun gridHeaderText(
    dayKey: String?,
    count: Int,
    today: LocalDate = LocalDate.now(),
): Pair<String, String> {
    val countText = if (count == 1) "1 item" else "$count items"
    val date = parseIsoDay(dayKey) ?: return "Earlier" to countText
    return when (date) {
        today, today.minusDays(1) -> {
            val weekday = date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault())
            val month = date.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())
            dayLabel(dayKey, today) to "$weekday, $month ${date.dayOfMonth} · $countText"
        }
        else -> dayLabel(dayKey, today) to countText
    }
}
