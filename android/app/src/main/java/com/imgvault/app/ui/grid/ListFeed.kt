package com.imgvault.app.ui.grid

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalDate

/**
 * The list layout (parity #19) — the web's grid/list toggle on the
 * phone: one row per item under the same counted date headers,
 * with the same timeline rail (#18). The justified grid stays the
 * default; this is the remembered alternative, shared by gallery
 * and vault like the grid is.
 *
 * Entries reuse [GridEntry] (header + one-item rows) so the date
 * stops, headers and rail are literally the grid's, not a copy.
 */
fun <T> buildListEntries(
    items: List<T>,
    dayKeyOf: (T) -> String?,
    today: LocalDate = LocalDate.now(),
): List<GridEntry<T>> {
    val entries = mutableListOf<GridEntry<T>>()
    var index = 0
    while (index < items.size) {
        val dayKey = dayKeyOf(items[index])
        val label = dayLabel(dayKey, today)
        var end = index
        while (end < items.size && dayLabel(dayKeyOf(items[end]), today) == label) end++
        val (headerLabel, headerDetail) = gridHeaderText(dayKey, end - index, today)
        entries += GridEntry.Header(headerLabel, headerDetail, dayKey)
        for (i in index until end) {
            entries += GridEntry.Photos(
                GridRow(listOf(GridTile(items[i], 0f)), 0f),
            )
        }
        index = end
    }
    return entries
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun <T> ListFeed(
    items: List<T>,
    dayKeyOf: (T) -> String?,
    keyOf: (T) -> String,
    modifier: Modifier = Modifier,
    bottomPaddingDp: Float = 0f,
    initialEntryIndex: Int = 0,
    onFirstVisibleKey: (String?) -> Unit = {},
    showRail: Boolean = true,
    row: @Composable (item: T) -> Unit,
) {
    val dayState = rememberUpdatedState(dayKeyOf)
    val entries = remember(items) {
        buildListEntries(items, dayKeyOf = { dayState.value(it) })
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialEntryIndex
            .coerceIn(0, (entries.size - 1).coerceAtLeast(0)),
    )
    val anchorState = rememberUpdatedState(onFirstVisibleKey)
    LaunchedEffect(entries) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
            anchorState.value(firstKeyOfEntry(entries, index, keyOf))
        }
    }
    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = GRID_EDGE_PADDING_DP.dp,
                end = GRID_EDGE_PADDING_DP.dp,
                bottom = bottomPaddingDp.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            entries.forEachIndexed { index, entry ->
                when (entry) {
                    is GridEntry.Header -> stickyHeader(
                        key = "header-$index-${entry.dayKey}",
                    ) {
                        GridDateHeader(entry.label, entry.detail)
                    }
                    is GridEntry.Photos -> item(
                        key = "row-${keyOf(entry.row.tiles[0].item)}",
                    ) {
                        row(entry.row.tiles[0].item)
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)) }
        }
        if (showRail) DateRail(
            stops = dateStopsOf(entries),
            entryCount = entries.size,
            listState = listState,
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(bottom = bottomPaddingDp.dp),
        )
    }
}
