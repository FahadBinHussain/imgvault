@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.upload

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkManager
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.upload.QueuedUpload
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadStatus
import com.imgvault.app.data.upload.UploadWorker
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class QueueViewModel : ViewModel() {
    private val queue = ServiceLocator.uploadQueue
    val items = queue.items.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val hasTelegramToken: Boolean get() = !ServiceLocator.settings.telegramBotToken.isNullOrBlank()

    /** start (or re-start) the upload for one queued item */
    fun startUpload(item: QueuedUpload, destination: UploadDestination, title: String) {
        viewModelScope.launch { queue.startUpload(item, destination, title) }
    }

    /** "Upload anyway" after a duplicate block — skips the check this once */
    fun uploadAnyway(item: QueuedUpload) {
        viewModelScope.launch {
            val updated = item.copy(ignoreDuplicate = true, duplicateBlocked = false)
            queue.update(updated)
            queue.startUpload(updated, item.destination, item.title.ifBlank { item.fileName.substringBeforeLast('.') })
        }
    }

    fun remove(item: QueuedUpload) {
        viewModelScope.launch {
            WorkManager.getInstance(ServiceLocator.appContextForWork())
                .cancelUniqueWork(UploadWorker.uniqueName(item.id))
            queue.remove(item.id)
        }
    }

    fun clearFinished() {
        viewModelScope.launch {
            val done = queue.list().filter {
                it.status == UploadStatus.DONE || it.status == UploadStatus.FAILED
            }
            for (item in done) queue.remove(item.id)
        }
    }
}

/**
 * The upload queue: everything the user shared into the app, waiting.
 *
 * A shared FILE lands here first — it does NOT upload on its own. The
 * user opens the app, taps the item, picks where it goes (TeraBox /
 * Telegram) in the modal, and the upload starts in WorkManager, so it
 * keeps going even after the app is killed. A shared REEL / page link
 * is different (1.0.41): it is extracted into a file on share and
 * uploads DIRECTLY to TeraBox, and only waits here as EXTRACTING /
 * UPLOADING / DONE. A failed item keeps its error on screen and can be
 * retried from the same modal.
 */
@Composable
fun QueueScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: QueueViewModel = viewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<QueuedUpload?>(null) }
    var refreshingSession by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Upload queue") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (items.any { it.status == UploadStatus.DONE || it.status == UploadStatus.FAILED }) {
                        TextButton(onClick = viewModel::clearFinished) { Text("Clear finished") }
                    }
                },
            )
        },
    ) { padding ->
        if (items.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Filled.CloudUpload, contentDescription = null)
                Spacer(Modifier.height(12.dp))
                Text(
                    "Nothing queued yet",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Share a photo or video from any app to ImgVault and it " +
                        "will wait here until you pick where it uploads. " +
                        "Share a reel link and it extracts the video and " +
                        "uploads it to TeraBox directly.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
            ) {
                items(items, key = { it.id }) { item ->
                    QueueRow(
                        item = item,
                        onClick = { selected = item },
                        onDelete = { viewModel.remove(item) },
                        onUploadAnyway = { viewModel.uploadAnyway(item) },
                    )
                }
            }
        }
    }

    val item = selected
    if (item != null) {
        UploadModal(
            item = item,
            telegramAvailable = viewModel.hasTelegramToken,
            onDismiss = { selected = null },
            refreshingSession = refreshingSession,
            onUpload = { destination, title ->
                // TeraBox writes need a fresh page context (jsToken +
                // bdstoken). The worker runs in the background and cannot
                // open a WebView, so refresh it HERE (foreground, the
                // Activity is right here) before the work is enqueued.
                // A failed refresh still enqueues — the worker fails
                // loudly with the real TeraBox error instead of silently
                // never starting.
                if (destination == UploadDestination.TERABOX) {
                    val refresher = ServiceLocator.teraBoxSessionRefresher
                    if (refresher.needsPageContext(11L * 60 * 60 * 1000)) {
                        refreshingSession = true
                        scope.launch {
                            runCatching { refresher.refresh(context) }
                            refreshingSession = false
                            viewModel.startUpload(item, destination, title)
                            selected = null
                        }
                        return@UploadModal
                    }
                }
                viewModel.startUpload(item, destination, title)
                selected = null
            },
            onDelete = {
                viewModel.remove(item)
                selected = null
            },
        )
    }
}

@Composable
private fun QueueRow(
    item: QueuedUpload,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    onUploadAnyway: () -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val icon = when {
                item.mimeType.startsWith("video/") -> Icons.Filled.Movie
                item.mimeType.startsWith("image/") -> Icons.Filled.Image
                else -> Icons.Filled.Description
            }
            Icon(icon, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    item.fileName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "from ${item.sourceApp} · ${formatSize(item.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when (item.status) {
                UploadStatus.DONE -> Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = "Uploaded",
                    tint = MaterialTheme.colorScheme.primary,
                )
                UploadStatus.FAILED -> Icon(
                    Icons.Filled.Error,
                    contentDescription = "Failed",
                    tint = MaterialTheme.colorScheme.error,
                )
                else -> IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = "Remove")
                }
            }
        }
        if (item.status == UploadStatus.EXTRACTING) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                "Extracting reel…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (item.status == UploadStatus.UPLOADING) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { item.progress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Uploading… ${item.progress}%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (item.status == UploadStatus.FAILED && item.error.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                item.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (item.status == UploadStatus.FAILED && item.duplicateBlocked) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onUploadAnyway) {
                Text("Upload anyway")
            }
        }
        if (item.status == UploadStatus.DONE) {
            Text(
                "Uploaded to ${item.destination.name.lowercase()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** where this queued file goes — the same choice the extension's upload modal asks */
@Composable
private fun UploadModal(
    item: QueuedUpload,
    telegramAvailable: Boolean,
    onDismiss: () -> Unit,
    onUpload: (UploadDestination, String) -> Unit,
    onDelete: () -> Unit,
    refreshingSession: Boolean = false,
) {
    var title by remember(item.id) { mutableStateOf(item.title) }
    var destination by remember(item.id) { mutableStateOf(item.destination) }
    val canUpload = !item.isLinkOnly

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload to ImgVault") },
        text = {
            Column {
                Text(
                    item.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${formatSize(item.sizeBytes)} · from ${item.sourceApp}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                if (item.isLinkOnly) {
                    Text(
                        "This share was only a link, and the video could not " +
                            "be extracted from it — the reason is on the queue " +
                            "row. A reel that needs login needs Facebook logged " +
                            "in (Settings), then share it again. Or share the " +
                            "video file itself instead.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Upload to", style = MaterialTheme.typography.labelLarge)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { destination = UploadDestination.TERABOX },
                    ) {
                        RadioButton(
                            selected = destination == UploadDestination.TERABOX,
                            onClick = { destination = UploadDestination.TERABOX },
                        )
                        Text("TeraBox")
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (telegramAvailable) destination = UploadDestination.TELEGRAM
                        },
                    ) {
                        RadioButton(
                            selected = destination == UploadDestination.TELEGRAM,
                            onClick = { if (telegramAvailable) destination = UploadDestination.TELEGRAM },
                            enabled = telegramAvailable,
                        )
                        Column {
                            Text("Telegram")
                            if (!telegramAvailable) {
                                Text(
                                    "No bot token in Settings",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "The upload runs in the background and keeps going even " +
                            "if the app is closed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (canUpload) {
                Button(
                    onClick = { onUpload(destination, title) },
                    enabled = !refreshingSession,
                ) {
                    Text(if (refreshingSession) "Refreshing session…" else "Upload")
                }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) { Text("Delete") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    return "%.1f GB".format(mb / 1024.0)
}
