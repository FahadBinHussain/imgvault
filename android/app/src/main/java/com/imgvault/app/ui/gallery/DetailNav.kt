package com.imgvault.app.ui.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.imgvault.app.ui.theme.BrandColors

/**
 * Detail prev/next navigation (parity #33).
 *
 * The extension lightbox arrows walk the list the user opened the
 * item FROM — the active search / kind filter / sort / collection
 * scope, in display order — and stop at both ends (no wrap). The
 * grid hands that exact ordered id list over at tap time; the detail
 * screen walks it. Arrows, not swipe: the media pane already owns
 * horizontal gestures (zoom pan, video seek), and a swipe layered
 * over them would fight both — the extension's own affordance is
 * arrows too.
 *
 * The holder is process-local on purpose: it is a navigation hint,
 * not data. A cold start straight into detail (process death) has
 * no list, so no arrows draw — never a fake position.
 */
object DetailNavList {
    @Volatile
    var ids: List<String> = emptyList()
        private set

    fun set(ids: List<String>) {
        this.ids = ids
    }
}

/** where [id] sits in the handed-over list, or -1 when it is not in it */
fun detailNavIndex(ids: List<String>, id: String): Int = ids.indexOf(id)

/** the previous id, or null at the start — stops, never wraps */
fun detailPrevId(ids: List<String>, id: String): String? {
    val index = detailNavIndex(ids, id)
    return if (index > 0) ids[index - 1] else null
}

/** the next id, or null at the end — stops, never wraps */
fun detailNextId(ids: List<String>, id: String): String? {
    val index = detailNavIndex(ids, id)
    return if (index in 0 until ids.lastIndex) ids[index + 1] else null
}

/** "3 / 42" — blank when the item is not in the handed-over list */
fun detailPositionLabel(ids: List<String>, id: String): String {
    val index = detailNavIndex(ids, id)
    return if (index < 0 || ids.size < 2) "" else "${index + 1} / ${ids.size}"
}

/**
 * The prev / position / next row both detail screens pin above their
 * actions. Draws nothing when there is nowhere to go (single item,
 * or no list handed over) — an arrow that cannot move is not drawn
 * disabled-and-mute; at an end, that side's arrow disables and the
 * position label says why.
 */
@Composable
fun DetailNavRow(
    ids: List<String>,
    currentId: String,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = detailPositionLabel(ids, currentId)
    if (label.isEmpty()) return
    val prev = detailPrevId(ids, currentId)
    val next = detailNextId(ids, currentId)
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .background(Color.White.copy(alpha = 0.05f), RoundedCornerShape(18.dp))
            .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(18.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        IconButton(
            onClick = { prev?.let(onNavigate) },
            enabled = prev != null,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Previous item",
                tint = if (prev != null) BrandColors.OnBackground else BrandColors.Faint,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = BrandColors.Muted,
        )
        IconButton(
            onClick = { next?.let(onNavigate) },
            enabled = next != null,
        ) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = "Next item",
                tint = if (next != null) BrandColors.OnBackground else BrandColors.Faint,
            )
        }
    }
}
