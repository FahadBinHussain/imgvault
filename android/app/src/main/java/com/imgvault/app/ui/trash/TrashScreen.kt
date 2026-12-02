@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.trash

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.trash.TrashLogic
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * The trash: soft-deleted items, newest trashed first.
 *
 * Restore puts the row back in the gallery (and back in the vault when
 * it shows vault provenance). Delete forever removes the host copies
 * first — the dialog says exactly which hosts will be cleaned and which
 * copies need a hand delete — and only then drops the row. A delete that
 * fails keeps the row here and says why, so the user can fix the host
 * and retry instead of losing the ids.
 */
@Composable
fun TrashScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TrashViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf<MediaItem?>(null) }
    var confirmEmpty by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.load() }

    val items = (state as? TrashUiState.Ready)?.items.orEmpty()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Trash") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (items.isNotEmpty()) {
                        TextButton(onClick = { confirmEmpty = true }, enabled = !busy) {
                            Text("Empty trash")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (val current = state) {
                TrashUiState.Loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }

                is TrashUiState.Failed -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "The trash could not be loaded",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(onClick = { viewModel.load() }) { Text("Retry") }
                }

                is TrashUiState.Ready -> {
                    current.notice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                    if (current.items.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Trash is empty.\nDeleted items stay here until you delete them forever.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(current.items, key = { it.id }) { item ->
                                TrashRow(
                                    item = item,
                                    enabled = !busy,
                                    onRestore = { viewModel.restore(item.id) },
                                    onDelete = { confirmDelete = item },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    confirmDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { if (!busy) confirmDelete = null },
            title = { Text("Delete forever?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = item.title.ifBlank { item.fileName.ifBlank { item.id } })
                    deletePlanLines(item).forEach { line ->
                        Text(
                            text = "• $line",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = "This cannot be undone. A host delete that fails keeps the item in trash.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            // A TeraBox delete needs a fresh page context
                            // (jsToken + bdstoken + dp-logid); refresh it here
                            // in the foreground — a worker cannot open a
                            // WebView — the same pattern as the upload modal.
                            val plan = TrashLogic.hostPlan(item)
                            if (plan.teraboxPath != null || plan.teraboxFsId != null ||
                                plan.vaultBlobHost == "terabox"
                            ) {
                                val refresher = ServiceLocator.teraBoxSessionRefresher
                                if (refresher.needsPageContext(11L * 60 * 60 * 1000)) {
                                    runCatching { refresher.refresh(context) }
                                }
                            }
                            viewModel.deleteForever(item.id)
                            confirmDelete = null
                        }
                    },
                ) { Text("Delete forever") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }

    if (confirmEmpty) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmEmpty = false },
            title = { Text("Empty the trash?") },
            text = {
                Text(
                    text = "Every trashed item is deleted forever, host copies first. " +
                        "An item whose host delete fails stays in trash and stops the rest.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        viewModel.emptyTrash()
                        confirmEmpty = false
                    },
                ) { Text("Empty trash") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmEmpty = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TrashRow(
    item: MediaItem,
    enabled: Boolean,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val thumb = item.thumbnail("imgbb")
        if (thumb.isNotEmpty()) {
            AsyncImage(
                model = thumb,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(64.dp),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (item.isVideo) Icons.Filled.PlayArrow else Icons.Filled.Image,
                    contentDescription = null,
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title.ifBlank { item.fileName.ifBlank { item.id } },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
            )
            Text(
                text = "Deleted ${item.deletedAt.take(10)}" +
                    (item.fileSize?.let { " · ${formatSize(it)}" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onRestore, enabled = enabled) { Text("Restore") }
        TextButton(onClick = onDelete, enabled = enabled) { Text("Delete") }
    }
}

/** what the delete-forever dialog tells the user will happen, host by host */
private fun deletePlanLines(item: MediaItem): List<String> {
    val plan = TrashLogic.hostPlan(item)
    val lines = mutableListOf<String>()
    plan.teraboxPath?.let { lines += "TeraBox copy ($it) will be deleted." }
    if (plan.teraboxPath == null && plan.teraboxFsId != null) {
        lines += "TeraBox copy (by file id) will be deleted."
    }
    if (plan.telegramMessageIds.isNotEmpty()) {
        lines += "${plan.telegramMessageIds.size} Telegram post(s) will be deleted."
    }
    plan.imgbbDeleteUrl?.let { lines += "ImgBB copy will be deleted." }
    plan.pixvidDeleteUrl?.let { lines += "Pixvid copy will be deleted." }
    if (TrashLogic.wasVaultItem(item)) {
        lines += "Encrypted vault blob will be deleted from ${plan.vaultBlobHost ?: "its host"}."
    }
    lines += plan.manualWarnings
    if (lines.isEmpty()) {
        lines += "No host copies are stored for this item — only the gallery row will be deleted."
    }
    return lines
}

private fun formatSize(bytes: Long): String {
    if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    if (bytes >= 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    return "$bytes B"
}
