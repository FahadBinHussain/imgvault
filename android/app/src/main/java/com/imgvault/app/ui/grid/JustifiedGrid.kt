@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.grid

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.ui.theme.BrandColors

/**
 * The feed itself: date headers with the rows under them.
 *
 * The shared drawing of the justified grid — the gallery AND the
 * vault use it, so both look and behave the same: every tile keeps
 * its item's ORIGINAL aspect ratio (the geometry is [buildGrid];
 * the 1.0.62 uniform square crop was rejected by the user), rows
 * share one height and fill the width, the date header sticks to
 * the top while its day is on screen, and a pinch changes the row
 * density between about two and about five photos per row.
 *
 * The caller only says what a tile looks like.
 *
 * Density is CONTROLLED by the caller (parity #21): the pinch used
 * to live in a screen-local remember and reset on every restart.
 * Now the caller owns the value — gallery and vault read the one
 * persisted setting and write pinch changes back — so the grid
 * opens at the size the user left it, on both surfaces.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun <T> JustifiedGrid(
    items: List<T>,
    ratioOf: (T) -> Float,
    dayKeyOf: (T) -> String?,
    modifier: Modifier = Modifier,
    bottomPaddingDp: Float = 0f,
    density: Float = AppSettings.GRID_DENSITY_DEFAULT,
    onDensityChange: (Float) -> Unit = {},
    /** stable item key for entry keys + the grid/list anchor */
    keyOf: (T) -> String = { "" },
    /** entry to open at (mode switch keeps the place) */
    initialEntryIndex: Int = 0,
    /** first visible item key, for the grid/list anchor */
    onFirstVisibleKey: (String?) -> Unit = {},
    /** date rail only under a date sort — other sorts repeat headers */
    showRail: Boolean = true,
    tile: @Composable (item: T, widthDp: Float, heightDp: Float) -> Unit,
) {
    // pinch density around three photos per row: zooming out packs
    // more, smaller tiles in, zooming in drops to two big ones
    val densityState = rememberUpdatedState(AppSettings.normalizeGridDensity(density))
    val onDensityChangeState = rememberUpdatedState(onDensityChange)
    val transformableState = rememberTransformableState { zoomChange, _, _ ->
        onDensityChangeState.value(
            (densityState.value * zoomChange)
                .coerceIn(AppSettings.GRID_DENSITY_MIN, AppSettings.GRID_DENSITY_MAX),
        )
    }
    val columns = AppSettings.gridColumnsFor(densityState.value)
    // the lambdas change with every recomposition - the grid must not be
    // rebuilt because of that, but it must never use a stale one either
    val dayState = rememberUpdatedState(dayKeyOf)
    val ratioState = rememberUpdatedState(ratioOf)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthDp = maxWidth.value
        val entries = remember(items, widthDp, columns) {
            buildGrid(
                items = items,
                ratioOf = { ratioState.value(it) },
                dayKeyOf = { dayState.value(it) },
                containerWidthDp = widthDp,
                targetRatio = columns.toFloat(),
            )
        }
        val listState = rememberLazyListState(
            initialFirstVisibleItemIndex = initialEntryIndex
                .coerceIn(0, (entries.size - 1).coerceAtLeast(0)),
        )
        val keyState = rememberUpdatedState(keyOf)
        val anchorState = rememberUpdatedState(onFirstVisibleKey)
        LaunchedEffect(entries) {
            snapshotFlow { listState.firstVisibleItemIndex }.collect { index ->
                anchorState.value(firstKeyOfEntry(entries, index) { keyState.value(it) })
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .transformable(state = transformableState),
                contentPadding = PaddingValues(bottom = bottomPaddingDp.dp),
                verticalArrangement = Arrangement.spacedBy(GRID_GAP_DP.dp),
            ) {
                entries.forEachIndexed { index, entry ->
                    when (entry) {
                        is GridEntry.Header -> stickyHeader(
                            key = "header-$index-${entry.dayKey}",
                        ) {
                            GridDateHeader(entry.label, entry.detail)
                        }
                        is GridEntry.Photos -> item(
                            key = "photos-" + (entry.row.tiles.firstOrNull()
                                ?.let { keyOf(it.item) }?.ifEmpty { index.toString() }
                                ?: index.toString()),
                        ) {
                            GridRowView(entry.row, tile)
                        }
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
            // timeline scrollbar (parity #18): drag to jump by date.
            // Overlay sibling — its drags never reach the pinch or
            // the pull-to-refresh around the feed.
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
}

/** the date header: the day in bold, its date + count muted beside it */
@Composable
fun GridDateHeader(label: String, detail: String = "") {
    Row(
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            // OPAQUE, always: the header sticks while the previous
            // day's rows scroll under it, and at 0.92 alpha those
            // tiles ghosted through the header text (Dec 17
            // screenshot — "Sunday, December 6" over tile tops).
            .background(BrandColors.Background)
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = BrandColors.OnBackground,
        )
        if (detail.isNotEmpty()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Faint,
                modifier = Modifier.padding(bottom = 1.dp),
            )
        }
    }
}

/** one justified row: tiles share the height, widths keep each aspect */
@Composable
private fun <T> GridRowView(
    row: GridRow<T>,
    tile: @Composable (item: T, widthDp: Float, heightDp: Float) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(GRID_GAP_DP.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GRID_EDGE_PADDING_DP.dp),
    ) {
        row.tiles.forEach { entry ->
            tile(entry.item, entry.widthDp, row.heightDp)
        }
    }
}
