package com.imgvault.app.ui.common

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.ViewList
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.bulk.BulkProgress
import com.imgvault.app.ui.theme.BrandColors

/** grid/list segmented toggle (parity #19) — one shape, gallery + vault */
@Composable
fun ViewModeToggle(
    layout: String,
    onLayoutChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.06f),
        modifier = modifier.border(
            1.dp,
            BrandColors.OnBackground.copy(alpha = 0.10f),
            RoundedCornerShape(12.dp),
        ),
    ) {
        Row {
            ViewModeButton(
                selected = layout != AppSettings.FEED_LAYOUT_LIST,
                description = "Grid view",
                onClick = { onLayoutChange(AppSettings.FEED_LAYOUT_GRID) },
            ) {
                Icon(Icons.Filled.GridView, contentDescription = "Grid view", modifier = Modifier.size(18.dp))
            }
            ViewModeButton(
                selected = layout == AppSettings.FEED_LAYOUT_LIST,
                description = "List view",
                onClick = { onLayoutChange(AppSettings.FEED_LAYOUT_LIST) },
            ) {
                Icon(Icons.Filled.ViewList, contentDescription = "List view", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ViewModeButton(
    selected: Boolean,
    description: String,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) BrandColors.Accent.copy(alpha = 0.55f) else Color.Transparent,
        contentColor = if (selected) BrandColors.OnAccent else BrandColors.Muted,
        modifier = Modifier
            .padding(2.dp)
            .clickable(onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(width = 36.dp, height = 30.dp),
        ) { icon() }
    }
}

/** bulk run progress (parity #16/#17/#29): item n of m, bytes when known */
@Composable
fun BulkProgressDialog(title: String, progress: BulkProgress) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = progress.line,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                )
                if (progress.bytesTotal > 0 && progress.bytesRead >= 0) {
                    LinearProgressIndicator(
                        progress = {
                            (progress.bytesRead.toFloat() / progress.bytesTotal)
                                .coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "${formatBulkBytes(progress.bytesRead)} of " +
                            formatBulkBytes(progress.bytesTotal),
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Muted,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = "Items run one at a time; a failure is counted " +
                        "and named at the end, it does not stop the rest.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                )
            }
        },
        confirmButton = {},
    )
}

/** the counted bulk summary — partial success named, never hidden */
@Composable
fun BulkSummaryDialog(title: String, summary: String, onDone: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(title) },
        text = { Text(summary) },
        confirmButton = {
            TextButton(onClick = onDone) { Text("Done") }
        },
    )
}

private fun formatBulkBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
