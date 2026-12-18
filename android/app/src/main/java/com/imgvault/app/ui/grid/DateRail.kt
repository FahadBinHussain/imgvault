package com.imgvault.app.ui.grid

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The timeline scrollbar (parity #18): a date rail down the right
 * edge of the feed. Drag the handle and the feed jumps by date,
 * with a bubble naming the section under the handle — the
 * extension's date rail, on the shared grid/list.
 *
 * It is an overlay sibling of the LazyColumn, not part of it: the
 * rail consumes its own vertical drags, so it never fights the
 * pinch density (two fingers on the tiles) or pull-to-refresh
 * (a pull that starts on the tiles). A one-finger drag that starts
 * ON the rail is a scrub, by design.
 */
@Composable
fun DateRail(
    stops: List<DateStop>,
    entryCount: Int,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    if (!shouldShowDateRail(stops, entryCount)) return
    val scope = rememberCoroutineScope()
    var dragFraction by remember(entryCount) { mutableStateOf<Float?>(null) }
    var scrollJob by remember { mutableStateOf<Job?>(null) }

    // where the feed is now: first visible entry over the whole feed
    val currentFraction = railFractionForIndex(
        listState.firstVisibleItemIndex,
        entryCount,
    )
    val fraction = dragFraction ?: currentFraction
    val bubbleStop = dateStopAt(
        stops,
        railIndexForFraction(fraction, entryCount),
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxHeight()
            .width(36.dp),
    ) {
        val density = LocalDensity.current
        val railHeight = maxHeight
        val trackHeightPx = with(density) { (railHeight - 32.dp).toPx() }
            .coerceAtLeast(1f)

        fun scrubTo(fractionValue: Float) {
            val clamped = fractionValue.coerceIn(0f, 1f)
            dragFraction = clamped
            val target = railIndexForFraction(clamped, entryCount)
            scrollJob?.cancel()
            scrollJob = scope.launch { listState.scrollToItem(target) }
        }

        // the track
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .width(4.dp)
                .fillMaxHeight(0.96f)
                .clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.14f)),
        )
        // the handle + its drag surface (the whole rail column)
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(36.dp)
                .pointerInput(entryCount) {
                    detectVerticalDragGestures(
                        onDragStart = { offset ->
                            scrubTo((offset.y - 16.dp.toPx()) / trackHeightPx)
                        },
                        onDragEnd = { dragFraction = null },
                        onDragCancel = { dragFraction = null },
                        onVerticalDrag = { change, dragAmount ->
                            change.consume()
                            val start = dragFraction ?: currentFraction
                            scrubTo(start + dragAmount / trackHeightPx)
                        },
                    )
                },
        ) {
            val handleY = (16.dp.value + fraction *
                ((railHeight.value - 32f).coerceAtLeast(1f)) -
                22f).coerceAtLeast(0f)
            Surface(
                shape = RoundedCornerShape(11.dp),
                color = if (dragFraction != null) {
                    BrandColors.Accent
                } else {
                    BrandColors.SurfaceVariant.copy(alpha = 0.92f)
                },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset {
                        IntOffset(
                            0,
                            with(density) { handleY.dp.toPx() }.roundToInt(),
                        )
                    }
                    .size(width = 22.dp, height = 44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = "↕",
                        style = MaterialTheme.typography.labelMedium,
                        color = BrandColors.OnBackground,
                    )
                }
            }
        }
        // the date bubble, only while scrubbing
        if (dragFraction != null && bubbleStop != null) {
            val bubbleY = (fraction * (railHeight.value - 32f) - 6f)
                .coerceIn(0f, (railHeight.value - 56f).coerceAtLeast(0f))
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = BrandColors.Accent,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset {
                        IntOffset(
                            with(density) { (-44).dp.toPx() }.roundToInt(),
                            with(density) { bubbleY.dp.toPx() }.roundToInt(),
                        )
                    },
            ) {
                Text(
                    text = dateBubbleText(bubbleStop),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                )
            }
        }
    }
}
