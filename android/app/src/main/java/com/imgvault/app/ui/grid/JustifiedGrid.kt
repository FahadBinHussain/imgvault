@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.grid

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.imgvault.app.ui.theme.BrandColors
import kotlin.math.roundToInt

/**
 * The feed itself: date headers with the rows under them.
 *
 * The shared drawing of the approved uniform grid — the gallery AND
 * the vault use it, so both look and behave the same: square tiles in
 * three columns (the geometry is [buildUniformGrid]), the date header
 * sticks to the top while its day is on screen, and a pinch changes
 * the column count between two and five. [ratioOf] is kept in the
 * signature for the callers that already pass it; square tiles crop,
 * so the ratio no longer shapes the row.
 *
 * The caller only says what a tile looks like.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun <T> JustifiedGrid(
    items: List<T>,
    ratioOf: (T) -> Float,
    dayKeyOf: (T) -> String?,
    modifier: Modifier = Modifier,
    bottomPaddingDp: Float = 0f,
    tile: @Composable (item: T, widthDp: Float, heightDp: Float) -> Unit,
) {
    // pinch density around the approved three columns: zooming out
    // packs more columns in, zooming in drops to two big tiles
    var density by remember { mutableFloatStateOf(1f) }
    val transformableState = rememberTransformableState { zoomChange, _, _ ->
        density = (density * zoomChange).coerceIn(0.55f, 1.8f)
    }
    val columns = (GRID_COLUMNS / density).roundToInt().coerceIn(2, 5)
    // the lambdas change with every recomposition - the grid must not be
    // rebuilt because of that, but it must never use a stale one either
    val dayState = rememberUpdatedState(dayKeyOf)
    @Suppress("UNUSED_EXPRESSION")
    ratioOf

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthDp = maxWidth.value
        val entries = remember(items, widthDp, columns) {
            buildUniformGrid(
                items = items,
                dayKeyOf = { dayState.value(it) },
                containerWidthDp = widthDp,
                columns = columns,
            )
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .transformable(state = transformableState),
            contentPadding = PaddingValues(bottom = bottomPaddingDp.dp),
            verticalArrangement = Arrangement.spacedBy(GRID_GAP_DP.dp),
        ) {
            entries.forEach { entry ->
                when (entry) {
                    is GridEntry.Header -> stickyHeader {
                        GridDateHeader(entry.label, entry.detail)
                    }
                    is GridEntry.Photos -> item {
                        GridRowView(entry.row, tile)
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)) }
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
            .background(BrandColors.Background.copy(alpha = 0.92f))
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

/** one row of square tiles */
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
