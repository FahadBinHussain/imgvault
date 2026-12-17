@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.upload

import androidx.activity.ComponentActivity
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkManager
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.upload.QueuedUpload
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadStatus
import com.imgvault.app.data.upload.UploadWorker
import com.imgvault.app.data.upload.extractLinkShare
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class QueueViewModel : ViewModel() {
    private val queue = ServiceLocator.uploadQueue
    val items = queue.items.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val hasTelegramToken: Boolean get() = !ServiceLocator.settings.telegramBotToken.isNullOrBlank()
    val hasImgbbKey: Boolean get() = !ServiceLocator.settings.imgbbApiKey.isNullOrBlank()
    val hasPixvidKey: Boolean get() = !ServiceLocator.settings.pixvidApiKey.isNullOrBlank()
    val hasFilemoonKey: Boolean get() = !ServiceLocator.settings.filemoonApiKey.isNullOrBlank()
    val hasUdropKeys: Boolean get() =
        !ServiceLocator.settings.udropKey1.isNullOrBlank() &&
            !ServiceLocator.settings.udropKey2.isNullOrBlank()

    /** the vault toggle is only offered while the vault is unlocked (the key lives in memory) */
    val isVaultUnlocked: Boolean get() = ServiceLocator.vaultRepository.masterKey() != null

    /** start (or re-start) the upload for one queued item */
    fun startUpload(item: QueuedUpload, destination: UploadDestination, title: String, uploadToVault: Boolean = false) {
        viewModelScope.launch { queue.startUpload(item, destination, title, uploadToVault) }
    }

    /** "Upload anyway" after a duplicate block — skips the check this once */
    fun uploadAnyway(item: QueuedUpload) {
        viewModelScope.launch {
            val updated = item.copy(ignoreDuplicate = true, duplicateBlocked = false)
            queue.update(updated)
            queue.startUpload(
                updated,
                item.destination,
                item.title.ifBlank { item.fileName.substringBeforeLast('.') },
                item.uploadToVault,
            )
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
 * The pre-download pick (1.0.59): a link row that has never produced
 * a file. The modal offers the destination BEFORE any download —
 * Upload extracts first, then uploads to the picked host. Also true
 * for a FAILED link row: Upload retries the extraction from the same
 * modal. Pinned by `QueueModalGatingTest`.
 */
fun QueuedUpload.needsExtractionBeforeUpload(): Boolean =
    isLinkOnly && (status == UploadStatus.QUEUED || status == UploadStatus.FAILED)

/** the link row's extraction already failed: the modal shows the error, not the fresh-link form */
fun QueuedUpload.showsLinkError(): Boolean = isLinkOnly && status == UploadStatus.FAILED

/**
 * The modal's Upload button: every file row (as before) plus a fresh
 * or failed link row (extract first, or retry). An EXTRACTING link
 * row has no button — the download is already running.
 */
fun QueuedUpload.canUploadFromModal(): Boolean =
    !isLinkOnly || status == UploadStatus.QUEUED || status == UploadStatus.FAILED

/**
 * The upload queue: everything the user shared into the app, waiting.
 *
 * A shared FILE lands here first — it does NOT upload on its own. The
 * user opens the app, taps the item, picks where it goes (TeraBox /
 * Telegram) and whether it goes to the Secret Vault in the modal, and
 * the upload starts in WorkManager, so it keeps going even after the
 * app is killed. A shared REEL / page link waits here the same way
 * (1.0.59) — the app opens straight onto the modal for the first
 * shared item, the user picks the destination BEFORE any download,
 * and only then does the link extract and upload. A failed item keeps
 * its error on screen and can be retried from the same modal.
 */
@Composable
fun QueueScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: QueueViewModel = viewModel(),
    autoOpenItemId: String? = null,
    onAutoOpenConsumed: () -> Unit = {},
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<QueuedUpload?>(null) }
    var refreshingSession by remember { mutableStateOf(false) }
    var extracting by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Extraction runs in the ACTIVITY scope, not the screen's: the
    // download survives leaving the queue screen, the way it did when
    // MainActivity ran it (before 1.0.59). A plain screen scope would
    // cancel a 37 MB download the moment the user pressed Back.
    val extractionScope = (context as? ComponentActivity)?.lifecycleScope ?: scope

    // A share's first item auto-opens its modal — once. The effect
    // waits until the row shows up in the list (the DataStore Flow
    // lags the enqueue by a frame) and consumes the id, so a rotation
    // or recomposition never re-opens it.
    LaunchedEffect(autoOpenItemId, items) {
        val id = autoOpenItemId ?: return@LaunchedEffect
        val target = items.firstOrNull { it.id == id } ?: return@LaunchedEffect
        selected = target
        onAutoOpenConsumed()
    }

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
                        "Share a reel link and the app opens straight onto " +
                        "the pick — the download starts only after you " +
                        "choose where it goes. Nothing uploads before you choose.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 104.dp),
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
        // The single path that starts an upload for a row that HAS a
        // file: refresh the TeraBox page context first when the upload
        // writes to TeraBox (or the vault), then enqueue the worker and
        // close the modal.
        val beginUpload: (QueuedUpload, UploadDestination, String, Boolean) -> Unit =
            { ready, destination, title, uploadToVault ->
                if (destination == UploadDestination.TERABOX || uploadToVault) {
                    // TeraBox writes need a fresh page context (jsToken +
                    // bdstoken) — the vault save writes to TeraBox too, so
                    // it refreshes the same way. The worker runs in the
                    // background and cannot open a WebView, so refresh it
                    // HERE (foreground, the Activity is right here) before
                    // the work is enqueued. A failed refresh still enqueues
                    // — the worker fails loudly with the real TeraBox error
                    // instead of silently never starting.
                    val refresher = ServiceLocator.teraBoxSessionRefresher
                    if (refresher.needsPageContext(11L * 60 * 60 * 1000)) {
                        refreshingSession = true
                        scope.launch {
                            runCatching { refresher.refresh(context) }
                            refreshingSession = false
                            viewModel.startUpload(ready, destination, title, uploadToVault)
                            selected = null
                        }
                    } else {
                        viewModel.startUpload(ready, destination, title, uploadToVault)
                        selected = null
                    }
                } else {
                    viewModel.startUpload(ready, destination, title, uploadToVault)
                    selected = null
                }
            }
        UploadModal(
            item = item,
            telegramAvailable = viewModel.hasTelegramToken,
            imgbbAvailable = viewModel.hasImgbbKey,
            pixvidAvailable = viewModel.hasPixvidKey,
            filemoonAvailable = viewModel.hasFilemoonKey,
            udropAvailable = viewModel.hasUdropKeys,
            vaultUnlocked = viewModel.isVaultUnlocked,
            onDismiss = { selected = null },
            refreshingSession = refreshingSession,
            onUpload = { destination, title, uploadToVault ->
                if (item.needsExtractionBeforeUpload()) {
                    // Pre-download pick (1.0.59): the destination is
                    // already picked — extract NOW, then upload to it.
                    // The modal stays open while extracting (the
                    // EXTRACTING branch shows) and on failure stays open
                    // on the FAILED row (the error branch shows, Upload
                    // retries). `extracting` closes the double-tap
                    // window between the tap and the recomposition that
                    // hides the Upload button. Dismissing the modal
                    // without Upload downloads NOTHING — the row stays
                    // QUEUED for a later tap.
                    if (extracting) return@UploadModal
                    extracting = true
                    selected = item.copy(status = UploadStatus.EXTRACTING, error = "")
                    extractionScope.launch {
                        try {
                            extractLinkShare(context, item)
                        } finally {
                            extracting = false
                        }
                        val ready = ServiceLocator.uploadQueue.get(item.id)
                        if (ready == null) {
                            selected = null
                        } else if (ready.status == UploadStatus.FAILED) {
                            selected = ready
                        } else {
                            beginUpload(ready, destination, title, uploadToVault)
                        }
                    }
                } else {
                    beginUpload(item, destination, title, uploadToVault)
                }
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
                    if (item.isLinkOnly && item.status == UploadStatus.QUEUED)
                        "Shared link · from ${item.sourceApp} — tap to pick where it goes"
                    else "from ${item.sourceApp} · ${formatSize(item.sizeBytes)}",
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
                if (item.uploadToVault) "Saved to Secret Vault"
                else "Uploaded to ${item.destination.name.lowercase()}",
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
    imgbbAvailable: Boolean,
    pixvidAvailable: Boolean,
    filemoonAvailable: Boolean,
    udropAvailable: Boolean,
    vaultUnlocked: Boolean,
    onDismiss: () -> Unit,
    onUpload: (UploadDestination, String, Boolean) -> Unit,
    onDelete: () -> Unit,
    refreshingSession: Boolean = false,
) {
    var title by remember(item.id) { mutableStateOf(item.title) }
    var destination by remember(item.id) { mutableStateOf(item.destination) }
    var uploadToVault by remember(item.id) { mutableStateOf(item.uploadToVault) }
    val canUpload = item.canUploadFromModal()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload to ImgVault") },
        text = {
            Column {
                // A link row has no file yet: its fileName IS the shared
                // URL (truncated at intake), so show it as the link,
                // with no fake byte size — the size is the URL's length,
                // not a file's.
                Text(
                    item.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (item.isLinkOnly) "Shared link · from ${item.sourceApp}"
                    else "${formatSize(item.sizeBytes)} · from ${item.sourceApp}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                if (item.status == UploadStatus.EXTRACTING) {
                    Text(
                        "Extracting the media from this link… the upload " +
                            "to your picked host starts as soon as the " +
                            "download finishes.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    if (item.showsLinkError()) {
                        Text(
                            "This share was only a link, and no video or image " +
                                "could be extracted from it — the reason is on the queue " +
                                "row. A post that needs login needs Facebook logged " +
                                "in (Settings), then tap Upload below to try again. " +
                                "Or share the file itself instead.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Upload to Secret Vault", style = MaterialTheme.typography.labelLarge)
                            Text(
                                if (vaultUnlocked) "Encrypts the file and stores it hidden in the Secret Vault."
                                else "Unlock the vault in the Vault tab first.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = uploadToVault,
                            onCheckedChange = { if (vaultUnlocked) uploadToVault = it },
                            enabled = vaultUnlocked,
                        )
                    }
                    if (uploadToVault) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Stored as an opaque encrypted file on TeraBox" +
                                if (telegramAvailable) " and Telegram." else " (Telegram copy needs a bot token in Settings).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Upload to", style = MaterialTheme.typography.labelLarge)
                    // The host list is kind-aware (the extension's
                    // catalog: images pixvid/imgbb/telegram, videos
                    // filemoon/udrop/terabox/telegram — plus TeraBox for
                    // images, pre-existing on Android). A host with a
                    // blank key shows disabled with its reason. A link
                    // row has no file yet, so the kind is unknown: every
                    // host is offered, with no size or mime to partition
                    // on (the worker re-checks with the real file after
                    // extraction, and the picked host failing there fails
                    // loudly with the reason).
                    val options = destinationsForKind(
                        isVideo = item.mimeType.startsWith("video/"),
                        isImage = item.mimeType.startsWith("image/"),
                        hasPixvidKey = pixvidAvailable,
                        hasImgbbKey = imgbbAvailable,
                        hasFilemoonKey = filemoonAvailable,
                        hasUdropKeys = udropAvailable,
                        hasTelegramToken = telegramAvailable,
                        fileSizeBytes = if (item.isLinkOnly) 0L else item.sizeBytes,
                        fileName = if (item.isLinkOnly) "" else item.fileName,
                        mimeType = if (item.isLinkOnly) "" else item.mimeType,
                        unknownKind = item.isLinkOnly,
                    )
                    for (option in options) {
                        DestinationRow(
                            label = option.label,
                            note = option.disabledReason,
                            selected = destination == option.destination,
                            enabled = option.enabled && !uploadToVault,
                            onSelect = { if (!uploadToVault && option.enabled) destination = option.destination },
                        )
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
                    onClick = { onUpload(destination, title, uploadToVault) },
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

/** One host radio in the upload modal: a label, an optional "why it is off" note, and the radio. */
@Composable
private fun DestinationRow(
    label: String,
    note: String?,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { if (enabled) onSelect() },
    ) {
        RadioButton(
            selected = selected,
            onClick = { if (enabled) onSelect() },
            enabled = enabled,
        )
        Column {
            Text(label)
            if (note != null) {
                Text(
                    note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    return "%.1f GB".format(mb / 1024.0)
}
