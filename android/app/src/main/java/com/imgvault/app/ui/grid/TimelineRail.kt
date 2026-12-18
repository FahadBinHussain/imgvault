package com.imgvault.app.ui.grid

/**
 * Timeline scrollbar maths (parity #18) — pure, pinned by tests.
 *
 * The rail is a date scrubber over the date-grouped feed: dragging
 * the handle jumps the list by entry index, and the bubble names
 * the date section that index belongs to. It maps fraction <->
 * index only; the drawing + gestures live in [DateRail].
 */

/** one date section's place in the feed: entry index + its header text */
data class DateStop(
    val entryIndex: Int,
    val label: String,
    val detail: String = "",
)

/** the date stops of a built grid, in feed order */
fun <T> dateStopsOf(entries: List<GridEntry<T>>): List<DateStop> =
    entries.mapIndexedNotNull { index, entry ->
        (entry as? GridEntry.Header)?.let { DateStop(index, it.label, it.detail) }
    }

/** where an entry sits on the rail: 0 = top of feed, 1 = last entry */
fun railFractionForIndex(index: Int, entryCount: Int): Float {
    if (entryCount <= 1) return 0f
    return (index.toFloat() / (entryCount - 1)).coerceIn(0f, 1f)
}

/** the entry a rail fraction points at */
fun railIndexForFraction(fraction: Float, entryCount: Int): Int {
    if (entryCount <= 0) return 0
    val clamped = fraction.coerceIn(0f, 1f)
    return kotlin.math.round(clamped * (entryCount - 1)).toInt()
        .coerceIn(0, entryCount - 1)
}

/** the date section an entry belongs to: last stop at or before it */
fun dateStopAt(stops: List<DateStop>, entryIndex: Int): DateStop? =
    stops.lastOrNull { it.entryIndex <= entryIndex } ?: stops.firstOrNull()

/** the bubble text for a stop: "Tuesday, December 15" / "Today · Thu, Dec 17 · 6 items" */
fun dateBubbleText(stop: DateStop): String =
    if (stop.detail.isEmpty()) stop.label else "${stop.label} · ${stop.detail}"

/**
 * Whether the rail earns its place: a feed with one date section
 * (or a handful of entries) has nothing to scrub through, and a
 * rail over it would only cover tiles.
 */
fun shouldShowDateRail(stops: List<DateStop>, entryCount: Int): Boolean =
    stops.size >= 2 && entryCount >= 12

/** entry index containing the item with [key], or 0 — the mode-switch anchor */
fun <T> entryIndexOfKey(
    entries: List<GridEntry<T>>,
    keyOf: (T) -> String,
    key: String?,
): Int {
    if (key.isNullOrEmpty()) return 0
    val index = entries.indexOfFirst { entry ->
        entry is GridEntry.Photos && entry.row.tiles.any { keyOf(it.item) == key }
    }
    return if (index >= 0) index else 0
}

/** first item key of an entry (headers anchor to the row under them) */
fun <T> firstKeyOfEntry(
    entries: List<GridEntry<T>>,
    entryIndex: Int,
    keyOf: (T) -> String,
): String? {
    for (i in entryIndex.coerceAtLeast(0) until entries.size) {
        val entry = entries[i]
        if (entry is GridEntry.Photos && entry.row.tiles.isNotEmpty()) {
            return keyOf(entry.row.tiles[0].item)
        }
    }
    return null
}
