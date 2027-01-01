@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.upload

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.ContextCompat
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
import com.imgvault.app.data.upload.UploadKind
import com.imgvault.app.data.upload.UploadStatus
import com.imgvault.app.data.upload.UploadLogStatus
import com.imgvault.app.data.upload.UploadWorker
import com.imgvault.app.data.upload.uploadLogEntry
import android.widget.Toast
import com.imgvault.app.data.link.faviconUrlFor
import com.imgvault.app.data.upload.LinkMediaExtractor
import com.imgvault.app.data.upload.extractFirstUrl
import com.imgvault.app.data.upload.extractLinkShare
import com.imgvault.app.data.upload.extractedBatchRows
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.uploadKindOf
import com.imgvault.app.ui.common.BrandCard
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.HostTile
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.ui.common.StatusOk
import com.imgvault.app.ui.common.TabPageHeader
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class QueueViewModel : ViewModel() {
    private val queue = ServiceLocator.uploadQueue

    init {
        // DONE-queue verification (1.0.104): opening the Queue
        // re-checks every DONE row against the gallery; an
        // invisible success heals from the host listing or flips
        // to needs-attention — no retry/re-share needed
        viewModelScope.launch { ServiceLocator.doneQueueHealSweep.sweep() }
    }

    /**
     * Repair a needs-attention row (1.0.104): re-download from the
     * stored shared link and upload again through the normal
     * worker (its missing-payload path). No link = nothing to
     * re-download; the row error already names re-share.
     */
    fun repair(item: QueuedUpload) {
        if (com.imgvault.app.data.upload.extractFirstUrl(item.sourceText) == null) return
        viewModelScope.launch {
            queue.startUpload(
                item,
                item.destination,
                item.title.ifBlank { item.fileName.substringBeforeLast('.') },
                item.uploadToVault,
                destinations = item.effectiveDestinations,
            )
        }
    }

    val items = queue.items.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * The tags that already exist in the gallery (parity #8
     * suggestions), most-used first, from the local cache — the
     * sheet suggests real tags, never an invented catalogue.
     */
    val existingTags = ServiceLocator.galleryCache.observeAll()
        .map { com.imgvault.app.ui.gallery.GalleryFilter.tagCounts(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val hasTelegramToken: Boolean get() = !ServiceLocator.settings.telegramBotToken.isNullOrBlank()
    val hasImgbbKey: Boolean get() = !ServiceLocator.settings.imgbbApiKey.isNullOrBlank()
    val hasPixvidKey: Boolean get() = !ServiceLocator.settings.pixvidApiKey.isNullOrBlank()
    val hasFilemoonKey: Boolean get() = !ServiceLocator.settings.filemoonApiKey.isNullOrBlank()
    val hasUdropKeys: Boolean get() =
        !ServiceLocator.settings.udropKey1.isNullOrBlank() &&
            !ServiceLocator.settings.udropKey2.isNullOrBlank()

    /** the vault toggle is only offered while the vault is unlocked (the key lives in memory) */
    val isVaultUnlocked: Boolean get() = ServiceLocator.vaultRepository.masterKey() != null

    /** start (or re-start) the upload for one queued item, with the sheet's collection/tag pick (#8) */
    fun startUpload(
        item: QueuedUpload,
        destination: UploadDestination,
        title: String,
        uploadToVault: Boolean = false,
        collectionId: String? = null,
        collectionName: String? = null,
        tags: List<String>? = null,
        vaultHostKeys: List<String>? = null,
        destinations: List<UploadDestination>? = null,
    ) {
        viewModelScope.launch {
            queue.startUpload(
                item, destination, title, uploadToVault,
                collectionId, collectionName, tags, vaultHostKeys, destinations,
            )
        }
    }

    /** one sheet pick starts every waiting row of a picker batch (#5) */
    fun startBatchUpload(
        batch: List<QueuedUpload>,
        destinations: List<UploadDestination>,
        title: String,
        uploadToVault: Boolean,
        collectionId: String,
        collectionName: String,
        tags: List<String>,
        vaultHostKeys: List<String>,
    ) {
        viewModelScope.launch {
            for ((index, row) in batch.withIndex()) {
                queue.startUpload(
                    row,
                    destinations.firstOrNull() ?: row.destination,
                    // the sheet title names the first file only;
                    // the rest of a batch keep their own titles
                    if (index == 0 && title.isNotBlank()) title else row.title,
                    uploadToVault,
                    collectionId, collectionName, tags, vaultHostKeys,
                    destinations,
                )
            }
        }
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
                destinations = item.effectiveDestinations,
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
 * "Save as link" (parity #4): a link row whose shared text carries
 * a real URL can be saved as a link item instead of downloading
 * media — including a FAILED extraction row, where it is the
 * rescue path. Plain text with no URL cannot. Pinned by
 * `QueueModalGatingTest`.
 */
fun QueuedUpload.canSaveAsLink(): Boolean =
    isLinkOnly &&
        (status == UploadStatus.QUEUED || status == UploadStatus.FAILED) &&
        extractFirstUrl(sourceText) != null

/**
 * The upload queue — the approved mockup (1.0.67): header with the
 * real count, card rows with real states (uploading progress,
 * failed reason + Retry, done), and the destination pick as a
 * bottom sheet driven by the one generalized capability list —
 * hosts that cannot take the shared item's kind are greyed out
 * automatically with the reason on the row, never hidden.
 *
 * Behaviour is unchanged: a shared file waits here, the pick happens
 * before any download (1.0.59), dismissing downloads nothing, the
 * upload runs in WorkManager.
 */
@Composable
fun QueueScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: QueueViewModel = viewModel(),
    autoOpenItemId: String? = null,
    onAutoOpenConsumed: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenResolve: () -> Unit = {},
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val existingTags by viewModel.existingTags.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<QueuedUpload?>(null) }
    var refreshingSession by remember { mutableStateOf(false) }
    var extracting by remember { mutableStateOf(false) }
    var savingLink by remember { mutableStateOf(false) }
    var linkSaveError by remember { mutableStateOf<String?>(null) }
    var overflowOpen by remember { mutableStateOf(false) }
    var pasteOpen by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf<String?>(null) }
    var pasteBusy by remember { mutableStateOf(false) }
    var intakeBusy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notificationPermissionAsked by remember { mutableStateOf<Boolean?>(null) }
    var pendingUploadAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Granted or denied, the upload proceeds — permission only
        // controls the result notification, never the upload.
        notificationPermissionAsked = true
        scope.launch { ServiceLocator.settings.setNotificationPermissionAsked(true) }
        val action = pendingUploadAction
        pendingUploadAction = null
        action?.invoke()
    }
    fun withNotificationPermission(action: () -> Unit) {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        if (granted || notificationPermissionAsked == true) {
            action()
        } else {
            pendingUploadAction = action
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LaunchedEffect(Unit) {
        notificationPermissionAsked =
            ServiceLocator.settings.current().notificationPermissionAsked
        val notes = runCatching {
            ServiceLocator.uploadJournalReconciler.reconcile(processStart = false)
        }.getOrDefault(emptyList())
        if (notes.isNotEmpty()) {
            Toast.makeText(context, notes.first(), Toast.LENGTH_LONG).show()
        }
    }
    // In-app file picker (parity #5): system multi-document picker,
    // every file type (scene bundle parts included). Files copy
    // into the queue at once; the sheet then opens on the batch.
    // Dismissing that sheet uploads nothing.
    val pickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        intakeBusy = true
        scope.launch {
            try {
                val result = ServiceLocator.uploadQueue.enqueuePickedFiles(uris)
                when {
                    result.queued.isEmpty() -> Toast.makeText(
                        context,
                        "No picked file could be read — nothing was queued.",
                        Toast.LENGTH_LONG,
                    ).show()
                    result.unreadableFiles > 0 -> Toast.makeText(
                        context,
                        "${result.unreadableFiles} picked file(s) could not be read and were not queued.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
                result.queued.firstOrNull()?.let { selected = it }
            } catch (e: Exception) {
                Toast.makeText(
                    context,
                    "File picker intake failed: ${e.message ?: e::class.java.simpleName}",
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                intakeBusy = false
            }
        }
    }
    // Extraction runs in the ACTIVITY scope, not the screen's: the
    // download survives leaving the queue screen, the way it did when
    // MainActivity ran it (before 1.0.59). A plain screen scope would
    // cancel a 37 MB download the moment the user pressed Back.
    val extractionScope = (context as? ComponentActivity)?.lifecycleScope ?: scope

    // A share's first item auto-opens its sheet — once. The effect
    // waits until the row shows up in the list (the DataStore Flow
    // lags the enqueue by a frame) and consumes the id, so a rotation
    // or recomposition never re-opens it.
    LaunchedEffect(autoOpenItemId, items) {
        val id = autoOpenItemId ?: return@LaunchedEffect
        val target = items.firstOrNull { it.id == id } ?: return@LaunchedEffect
        selected = target
        onAutoOpenConsumed()
    }

    val hasFinished = items.any {
        it.status == UploadStatus.DONE || it.status == UploadStatus.FAILED
    }

    BrandPageBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            TabPageHeader(
                title = "Queue",
                subtitle = queueHeaderSubtitle(items),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                actions = {
                    Box {
                        CircleIconButton(
                            icon = Icons.Filled.MoreVert,
                            description = "More",
                            onClick = { overflowOpen = true },
                        )
                        DropdownMenu(
                            expanded = overflowOpen,
                            onDismissRequest = { overflowOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Add files") },
                                enabled = !intakeBusy,
                                onClick = {
                                    overflowOpen = false
                                    pickerLauncher.launch(arrayOf("*/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Paste URL") },
                                onClick = {
                                    overflowOpen = false
                                    pasteError = null
                                    pasteOpen = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Upload logs") },
                                onClick = {
                                    overflowOpen = false
                                    onOpenLogs()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Resolve host copies") },
                                onClick = {
                                    overflowOpen = false
                                    onOpenResolve()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Clear finished") },
                                enabled = hasFinished,
                                onClick = {
                                    overflowOpen = false
                                    viewModel.clearFinished()
                                },
                            )
                        }
                    }
                },
            )
            if (items.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Filled.CloudUpload,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(44.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Nothing queued yet",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = BrandColors.OnBackground,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Share a photo or video from any app to ImgVault and it " +
                            "will wait here until you pick where it uploads. " +
                            "Share a reel link and the app opens straight onto " +
                            "the pick — the download starts only after you " +
                            "choose where it goes. Nothing uploads before you choose.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrandColors.Muted,
                    )
                    Spacer(Modifier.height(18.dp))
                    Button(
                        onClick = { pickerLauncher.launch(arrayOf("*/*")) },
                        enabled = !intakeBusy,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BrandColors.Accent,
                            contentColor = BrandColors.OnAccent,
                        ),
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                        Text("Add files", modifier = Modifier.padding(start = 8.dp))
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { pasteError = null; pasteOpen = true },
                        shape = RoundedCornerShape(18.dp),
                    ) {
                        Icon(Icons.Filled.Link, contentDescription = null)
                        Text("Paste URL", modifier = Modifier.padding(start = 8.dp))
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 20.dp,
                        end = 20.dp,
                        top = 10.dp,
                        bottom = 104.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(items, key = { it.id }) { item ->
                        QueueRow(
                            item = item,
                            onClick = { selected = item },
                            onDelete = { viewModel.remove(item) },
                            onUploadAnyway = { viewModel.uploadAnyway(item) },
                            onRepair = { viewModel.repair(item) },
                            onStartNow = {
                                viewModel.startUpload(
                                    item,
                                    item.destination,
                                    item.title,
                                    item.uploadToVault,
                                    destinations = item.effectiveDestinations,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    if (pasteOpen) {
        AlertDialog(
            onDismissRequest = { if (!pasteBusy) pasteOpen = false },
            title = { Text("Paste URL") },
            text = {
                Column {
                    Text(
                        "The link queues exactly like a shared link — " +
                            "you pick where it goes before anything downloads.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrandColors.Muted,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it; pasteError = null },
                        label = { Text("https://…") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    pasteError?.let { error ->
                        Spacer(Modifier.height(10.dp))
                        Text(
                            error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = StatusBad,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !pasteBusy && pasteText.isNotBlank(),
                    onClick = {
                        pasteBusy = true
                        pasteError = null
                        scope.launch {
                            try {
                                val queued = ServiceLocator.uploadQueue
                                    .enqueuePastedUrl(pasteText)
                                pasteText = ""
                                pasteOpen = false
                                selected = queued
                            } catch (e: Exception) {
                                pasteError = e.message
                                    ?: "That link could not be queued."
                            } finally {
                                pasteBusy = false
                            }
                        }
                    },
                ) { Text(if (pasteBusy) "Queueing…" else "Add link") }
            },
            dismissButton = {
                TextButton(
                    enabled = !pasteBusy,
                    onClick = { pasteOpen = false },
                ) { Text("Cancel") }
            },
        )
    }

    val item = selected
    if (item != null) {
        // the waiting rows of this row's picker batch (#5) — the
        // sheet's pick applies to all of them; a lone row is a
        // batch of one
        val batchItems = if (item.batchId.isEmpty()) {
            listOf(item)
        } else {
            items.filter {
                it.batchId == item.batchId &&
                    (it.status == UploadStatus.QUEUED || it.status == UploadStatus.FAILED)
            }.ifEmpty { listOf(item) }
        }
        // The single path that starts an upload for a row that HAS a
        // file: refresh the TeraBox page context first when the upload
        // writes to TeraBox (or the vault), then enqueue the worker and
        // close the sheet.
        val beginUpload: (
            List<QueuedUpload>, List<UploadDestination>, String, Boolean, String, String,
            List<String>, List<String>,
        ) -> Unit =
            { readyBatch, destinations, title, uploadToVault, collectionId, collectionName, tags,
              vaultHostKeys ->
                fun start() {
                    viewModel.startBatchUpload(
                        readyBatch, destinations, title, uploadToVault,
                        collectionId, collectionName, tags, vaultHostKeys,
                    )
                    selected = null
                }
                if (UploadDestination.TERABOX in destinations || uploadToVault) {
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
                            start()
                        }
                    } else {
                        start()
                    }
                } else {
                    start()
                }
            }
        UploadSheet(
            item = item,
            batchItems = batchItems,
            telegramAvailable = viewModel.hasTelegramToken,
            imgbbAvailable = viewModel.hasImgbbKey,
            pixvidAvailable = viewModel.hasPixvidKey,
            filemoonAvailable = viewModel.hasFilemoonKey,
            udropAvailable = viewModel.hasUdropKeys,
            vaultUnlocked = viewModel.isVaultUnlocked,
            existingTags = existingTags,
            onDismiss = { selected = null },
            refreshingSession = refreshingSession,
            onUpload = { destinations, title, uploadToVault, collectionId, collectionName, tags, vaultHostKeys ->
                if (extracting) return@UploadSheet
              withNotificationPermission {
                if (item.needsExtractionBeforeUpload()) {
                    // Pre-download pick (1.0.59): the destination is
                    // already picked — extract NOW, then upload to it.
                    // The sheet stays open while extracting (the
                    // EXTRACTING branch shows) and on failure stays open
                    // on the FAILED row (the error branch shows, Upload
                    // retries). `extracting` closes the double-tap
                    // window between the tap and the recomposition that
                    // hides the Upload button. Dismissing the sheet
                    // without Upload downloads NOTHING — the row stays
                    // QUEUED for a later tap.
                    extracting = true
                    selected = item.copy(status = UploadStatus.EXTRACTING, error = "")
                    extractionScope.launch {
                        // the collection/tag pick lands on the row
                        // BEFORE the download (parity #8), so the
                        // extraction's extra files inherit it and a
                        // failed extraction keeps it for the retry
                        val pickedRow = item.copy(
                            destination = destinations.firstOrNull() ?: item.destination,
                            destinations = destinations,
                            collectionId = collectionId,
                            collectionName = collectionName,
                            tags = tags,
                            vaultHostKeys = vaultHostKeys,
                        )
                        ServiceLocator.uploadQueue.update(pickedRow)
                        try {
                            extractLinkShare(context, pickedRow)
                        } finally {
                            extracting = false
                        }
                        val ready = ServiceLocator.uploadQueue.get(item.id)
                        if (ready == null) {
                            selected = null
                        } else if (ready.status == UploadStatus.FAILED) {
                            selected = ready
                        } else {
                            // extra files the link yielded joined
                            // this row's batch — the one Upload tap
                            // starts them all with the sheet picks
                            val readyBatch = extractedBatchRows(
                                ServiceLocator.uploadQueue.list(),
                                ready,
                            )
                            beginUpload(
                                readyBatch, destinations, title, uploadToVault,
                                collectionId, collectionName, tags, vaultHostKeys,
                            )
                        }
                    }
                } else {
                    beginUpload(
                        batchItems, destinations, title, uploadToVault,
                        collectionId, collectionName, tags, vaultHostKeys,
                    )
                }
              }
            },
            onDelete = {
                viewModel.remove(item)
                selected = null
            },
            savingLink = savingLink,
            linkSaveError = linkSaveError,
            onSaveLink = { typedTitle, collectionId, tags ->
                // Save as link (parity #4): direct from the modal —
                // the rendered-page preview scrape needs the Activity,
                // and the work is one fetch + one insert. Dup re-check
                // first (caption+URL shares skip the intake check, and
                // the link may have been saved while the row waited).
                if (savingLink) return@UploadSheet
                val url = extractFirstUrl(item.sourceText)
                if (url == null) {
                    linkSaveError = "No URL found in the shared text — nothing to save as a link."
                    return@UploadSheet
                }
              withNotificationPermission {
                savingLink = true
                linkSaveError = null
                extractionScope.launch {
                    try {
                        if (ServiceLocator.galleryRepository.hasSavedLinkByUrl(url)) {
                            linkSaveError =
                                "Already saved — this link is already in your gallery."
                            return@launch
                        }
                        val scraped = LinkMediaExtractor(context, ServiceLocator.http)
                            .scrapeLinkSavePreview(url)
                        ServiceLocator.galleryRepository.insertLinkItem(
                            id = "android-share-${item.id}",
                            linkUrl = url,
                            pageTitle = typedTitle.ifBlank { scraped.title }.ifBlank { url },
                            previewImageUrl = scraped.previewImageUrl,
                            faviconUrl = faviconUrlFor(url),
                            collectionId = collectionId.ifBlank { null },
                            tags = tags,
                        )
                        ServiceLocator.uploadLogStore.appendQuietly(
                            uploadLogEntry(item, UploadLogStatus.SUCCESS, "Saved as a link item.")
                                .copy(hosts = listOf("link")),
                        )
                        ServiceLocator.uploadNotifier.notifySuccess(
                            queueId = item.id,
                            itemId = "android-share-${item.id}",
                            itemTitle = typedTitle.ifBlank { scraped.title }.ifBlank { url },
                            hosts = listOf("link"),
                        )
                        viewModel.remove(item)
                        selected = null
                        Toast.makeText(context, "Link saved to gallery", Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        // loud, in the sheet, row kept for retry
                        val reason = e.message ?: e::class.java.simpleName
                        linkSaveError = "Save as link failed: $reason"
                        ServiceLocator.uploadLogStore.appendQuietly(
                            uploadLogEntry(item, UploadLogStatus.FAILED, "Save as link failed: $reason")
                                .copy(hosts = listOf("link")),
                        )
                        ServiceLocator.uploadNotifier.notifyFailure(
                            item.id,
                            item.title.ifBlank { item.fileName },
                            listOf("link"),
                            "Save as link failed: $reason",
                        )
                    } finally {
                        savingLink = false
                    }
                }
              }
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
    onStartNow: () -> Unit = {},
    onRepair: () -> Unit = {},
) {
    BrandCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val kind = if (item.isLinkOnly) {
                    UploadKind.UNKNOWN
                } else {
                    uploadKindOf(item.mimeType, item.fileName)
                }
                val icon = when (kind) {
                    UploadKind.VIDEO -> Icons.Filled.Movie
                    UploadKind.IMAGE -> Icons.Filled.Image
                    UploadKind.AUDIO -> Icons.Filled.MusicNote
                    UploadKind.SCENE -> Icons.Filled.ViewInAr
                    UploadKind.UNKNOWN -> Icons.Filled.Link
                    else -> Icons.Filled.Description
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = BrandColors.SurfaceVariant,
                    modifier = Modifier.size(52.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            icon,
                            contentDescription = null,
                            tint = BrandColors.AccentSoft,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        item.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        color = BrandColors.OnBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        queueStatusLine(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = when (item.status) {
                            UploadStatus.FAILED -> StatusBad
                            UploadStatus.DONE -> StatusOk
                            else -> BrandColors.Muted
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // the link he shared (user order, 1.0.81) — from
                    // the row's stored sourceText, so existing rows
                    // show it too; direct file shares store no link
                    // and show nothing. Tap copies the full URL.
                    val sharedLink = queueSharedLink(item)
                    if (sharedLink != null) {
                        val clipboard = LocalClipboardManager.current
                        Text(
                            middleTruncate(sharedLink),
                            style = MaterialTheme.typography.bodySmall,
                            color = BrandColors.AccentSoft,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable {
                                clipboard.setText(AnnotatedString(sharedLink))
                            },
                        )
                    }
                }
                when (item.status) {
                    UploadStatus.DONE -> Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = "Uploaded",
                        tint = StatusOk,
                    )
                    UploadStatus.FAILED -> Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = BrandColors.SurfaceVariant,
                        modifier = Modifier.clickable(
                            onClick = if (item.needsRepair) onRepair else onClick,
                        ),
                    ) {
                        Text(
                            if (item.needsRepair) "Repair" else "Retry",
                            style = MaterialTheme.typography.labelLarge,
                            color = BrandColors.OnBackground,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                    else -> IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = "Remove",
                            tint = BrandColors.Muted,
                        )
                    }
                }
            }
            if (item.status == UploadStatus.EXTRACTING) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp)),
                    color = BrandColors.Accent,
                    trackColor = BrandColors.OnBackground.copy(alpha = 0.12f),
                )
            }
            if (item.status == UploadStatus.UPLOADING) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { item.progress / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp)),
                    color = BrandColors.Accent,
                    trackColor = BrandColors.OnBackground.copy(alpha = 0.12f),
                )
            }
            if (item.status == UploadStatus.QUEUED && !item.isLinkOnly) {
                // a waiting row is never a dead end (1.0.86): the
                // button names the next step — pick a destination,
                // or re-start an upload whose worker never began
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = if (item.workRequestedAtMs <= 0L) onClick else onStartNow,
                ) {
                    Text(queuedRowActionLabel(item))
                }
            }
            if (item.status == UploadStatus.FAILED && item.duplicateBlocked) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onUploadAnyway) {
                    Text("Upload anyway")
                }
            }
        }
    }
}

/**
 * Header counts only what is actually waiting/active (user bug,
 * 1.0.81: "18 items waiting" over 18 uploaded rows — done rows
 * were counted as waiting).
 */
internal fun queueHeaderSubtitle(items: List<QueuedUpload>): String {
    if (items.isEmpty()) return "Nothing waiting"
    val waiting = items.count { it.status == UploadStatus.QUEUED }
    val active = items.count {
        it.status == UploadStatus.UPLOADING || it.status == UploadStatus.EXTRACTING
    }
    val failed = items.count { it.status == UploadStatus.FAILED }
    val parts = mutableListOf<String>()
    if (waiting > 0) parts += "$waiting waiting"
    if (active > 0) parts += "$active uploading"
    if (failed > 0) parts += "$failed failed"
    if (parts.isEmpty()) return "All uploaded"
    return parts.joinToString(" · ")
}

/** the URL he shared, from the row's stored source text; null for direct file shares */
internal fun queueSharedLink(item: QueuedUpload): String? =
    com.imgvault.app.data.upload.extractFirstUrl(item.sourceText)

/** middle-truncate so host + tail both stay visible */
internal fun middleTruncate(text: String, maxLength: Int = 52): String {
    if (text.length <= maxLength) return text
    val keep = (maxLength - 1) / 2
    return text.take(keep) + "…" + text.takeLast(maxLength - 1 - keep)
}

/**
 * What a QUEUED row is waiting for (user bug, 1.0.86: he HAD picked
 * the destination in the modal and the row still just said
 * "Waiting"). workRequestedAtMs == 0 means no pick ever started an
 * upload; > 0 means the pick landed and the worker owes a start.
 */
internal fun queuedRowActionLabel(item: QueuedUpload): String =
    if (item.workRequestedAtMs <= 0L) "Choose destination" else "Start now"

/** the row's second line — the real state, with the reason when it failed */
internal fun queueStatusLine(item: QueuedUpload, nowMs: Long = System.currentTimeMillis()): String = when (item.status) {
    UploadStatus.EXTRACTING -> "Extracting from the link…"
    UploadStatus.UPLOADING ->
        (item.phase.ifBlank {
            "Uploading to ${item.effectiveDestinations.joinToString(" + ") { destinationLabel(it) }}"
        }) + " · ${item.progress}% · " +
            "${formatSize(item.sizeBytes * item.progress / 100)} / ${formatSize(item.sizeBytes)}"
    UploadStatus.FAILED ->
        if (item.error.isNotBlank()) "Failed · ${item.error}" else "Failed"
    UploadStatus.DONE -> when {
        item.uploadToVault -> "Saved to Secret Vault"
        item.warning.isNotBlank() -> item.warning
        else -> "Uploaded to ${item.effectiveDestinations.joinToString(" + ") { destinationLabel(it) }}"
    }
    UploadStatus.QUEUED -> when {
        item.isLinkOnly ->
            "Shared link · from ${item.sourceApp} — tap to pick where it goes"
        item.workRequestedAtMs <= 0L ->
            "Waiting for destination — tap to choose · from ${item.sourceApp} · ${formatSize(item.sizeBytes)}"
        item.error.isNotBlank() ->
            "Retrying — last attempt: ${item.error}"
        nowMs - item.workRequestedAtMs > 2 * 60_000L ->
            "Upload to ${item.effectiveDestinations.joinToString(" + ") { destinationLabel(it) }} " +
                "has not started yet — tap Start now · ${formatSize(item.sizeBytes)}"
        else ->
            "Upload queued to ${item.effectiveDestinations.joinToString(" + ") { destinationLabel(it) }} " +
                "— starting… · ${formatSize(item.sizeBytes)}"
    }
}

private fun destinationLabel(destination: UploadDestination): String =
    com.imgvault.app.data.model.hostLabel(destination.hostKey)

/**
 * The destination pick as a bottom sheet — the approved mockup.
 * Every host is listed; the generalized capability list greys out
 * the ones that cannot take this item's kind (automatically, from
 * the shared item), a missing key or an over-cap file greys with
 * its own reason. The vault toggle + Upload button close the sheet.
 */
@Composable
private fun UploadSheet(
    item: QueuedUpload,
    batchItems: List<QueuedUpload> = listOf(item),
    telegramAvailable: Boolean,
    imgbbAvailable: Boolean,
    pixvidAvailable: Boolean,
    filemoonAvailable: Boolean,
    udropAvailable: Boolean,
    vaultUnlocked: Boolean,
    onDismiss: () -> Unit,
    /** destinations, title, vault, collection id, collection name, tags (parity #7/#8) */
    onUpload: (
        List<UploadDestination>, String, Boolean, String, String, List<String>, List<String>,
    ) -> Unit,
    onDelete: () -> Unit,
    refreshingSession: Boolean = false,
    /** title, collection id, tags (parity #8) */
    onSaveLink: (String, String, List<String>) -> Unit = { _, _, _ -> },
    savingLink: Boolean = false,
    linkSaveError: String? = null,
    existingTags: List<com.imgvault.app.ui.gallery.GalleryFilter.TagCount> = emptyList(),
) {
    var title by remember(item.id) { mutableStateOf(item.title) }
    // multi-host pick (parity #7): every checked host gets a copy
    var destinations by remember(item.id) {
        mutableStateOf(item.effectiveDestinations.toSet())
    }
    var uploadToVault by remember(item.id) { mutableStateOf(item.uploadToVault) }
    // vault blob host pick (parity #25) — stored pick or the default legs
    var vaultHostKeys by remember(item.id) {
        mutableStateOf(
            item.vaultHostKeys.ifEmpty {
                com.imgvault.app.ui.vault.defaultVaultHosts(item.sizeBytes)
            },
        )
    }
    // collection + tag pick (parity #8) — starts from the row's
    // stored pick, so a retry sheet shows what was chosen before
    var collectionId by remember(item.id) { mutableStateOf(item.collectionId) }
    var collectionName by remember(item.id) { mutableStateOf(item.collectionName) }
    var pickedTags by remember(item.id) { mutableStateOf(item.tags) }
    // typed-but-not-added tag text — flushed into the pick on
    // Upload/Save so a typed tag is never silently dropped
    var newTagText by remember(item.id) { mutableStateOf("") }
    val effectiveTags = com.imgvault.app.data.normalizeEditTags(
        pickedTags + newTagText.split(',').map { it.trim() }.filter { it.isNotEmpty() },
    )
    // Save-as-link mode (parity #4) — only for a link row with a URL
    var saveAsLink by remember(item.id) { mutableStateOf(false) }
    val canSaveLink = item.canSaveAsLink()
    val canUpload = item.canUploadFromModal()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val options = if (batchItems.size > 1) {
        destinationsForBatch(
            items = batchItems.map { row ->
                BatchDestinationItem(
                    isVideo = row.mimeType.startsWith("video/"),
                    isImage = row.mimeType.startsWith("image/"),
                    fileSizeBytes = if (row.isLinkOnly) 0L else row.sizeBytes,
                    fileName = if (row.isLinkOnly) "" else row.fileName,
                    mimeType = if (row.isLinkOnly) "" else row.mimeType,
                    unknownKind = row.isLinkOnly,
                )
            },
            hasPixvidKey = pixvidAvailable,
            hasImgbbKey = imgbbAvailable,
            hasFilemoonKey = filemoonAvailable,
            hasUdropKeys = udropAvailable,
            hasTelegramToken = telegramAvailable,
        )
    } else {
        destinationsForKind(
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
    }
    // checked hosts must be able to take the item/batch — stale
    // picks that grey out drop off visibly, and an empty pick
    // starts on the first host that can
    LaunchedEffect(options) {
        val enabled = options.filter { it.enabled }.map { it.destination }.toSet()
        val kept = destinations intersect enabled
        destinations = kept.ifEmpty {
            options.firstOrNull { it.enabled }?.let { setOf(it.destination) }
                ?: emptySet()
        }
    }
    val pickedEnabled = destinations.any { picked ->
        options.firstOrNull { it.destination == picked }?.enabled == true
    }
    val orderedDestinations = options.map { it.destination }
        .filter { it in destinations }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = BrandColors.Surface,
        contentColor = BrandColors.OnBackground,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                "Upload to",
                style = MaterialTheme.typography.headlineSmall,
                color = BrandColors.OnBackground,
            )
            Text(
                if (batchItems.size > 1) {
                    "${batchItems.size} files · one pick for the batch · " +
                        "each file keeps its own title"
                } else {
                    sheetSubtitle(item)
                },
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(14.dp))
            if (item.status == UploadStatus.EXTRACTING) {
                Text(
                    "Extracting the media from this link… the upload " +
                        "to your picked host starts as soon as the " +
                        "download finishes.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = BrandColors.Muted,
                )
            } else {
                if (item.status == UploadStatus.FAILED && item.error.isNotBlank()) {
                    // the row truncates at 2 lines (1.0.94 user bug:
                    // "TeraBox precreate failed (…" — errno cut off);
                    // the sheet always shows the full reason
                    Text(
                        "Failed: ${item.error}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StatusBad,
                    )
                    Spacer(Modifier.height(12.dp))
                }
                if (item.showsLinkError()) {
                    Text(
                        "This share was only a link, and no video or image " +
                            "could be extracted from it — the reason is on the queue " +
                            "row. A post that needs login needs Facebook logged " +
                            "in (Settings), then tap Upload below to try again. " +
                            "Or pick Save as link to keep the link itself, " +
                            "or share the file itself instead.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = StatusBad,
                    )
                    Spacer(Modifier.height(12.dp))
                }
                if (canSaveLink) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ModeChip(
                            label = "Download media",
                            selected = !saveAsLink,
                            modifier = Modifier.weight(1f),
                            onClick = { saveAsLink = false },
                        )
                        ModeChip(
                            label = "Save as link",
                            selected = saveAsLink,
                            modifier = Modifier.weight(1f),
                            onClick = { saveAsLink = true },
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    if (saveAsLink) {
                        Text(
                            "Saves the link itself with its preview image — " +
                                "nothing is downloaded and no host is used.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = BrandColors.Muted,
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                }
                linkSaveError?.let { error ->
                    Text(
                        error,
                        style = MaterialTheme.typography.bodyMedium,
                        color = StatusBad,
                    )
                    Spacer(Modifier.height(12.dp))
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(if (batchItems.size > 1) "Title (first file)" else "Title") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = BrandColors.Accent,
                        unfocusedBorderColor = BrandColors.OnBackground.copy(alpha = 0.14f),
                        focusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                        unfocusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                        focusedTextColor = BrandColors.OnBackground,
                        unfocusedTextColor = BrandColors.OnBackground,
                        cursorColor = BrandColors.AccentSoft,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(14.dp))
                // collection + tags (parity #8) — applies to every
                // intake the sheet serves: file, link download,
                // save-as-link, scene, audio, vault. None picked =
                // the old behaviour, nothing forced.
                CollectionTagPick(
                    collectionId = collectionId,
                    collectionName = collectionName,
                    onCollectionPicked = { id, name ->
                        collectionId = id
                        collectionName = name
                    },
                    pickedTags = pickedTags,
                    onTagsChanged = { pickedTags = it },
                    newTagText = newTagText,
                    onNewTagTextChanged = { newTagText = it },
                    existingTags = existingTags,
                )
                Spacer(Modifier.height(14.dp))
                if (!saveAsLink) {
                for (option in options) {
                    DestinationRow(
                        option = option,
                        selected = option.destination in destinations,
                        selectable = option.enabled && !uploadToVault,
                        onSelect = {
                            if (!uploadToVault && option.enabled) {
                                destinations = if (option.destination in destinations) {
                                    destinations - option.destination
                                } else {
                                    destinations + option.destination
                                }
                            }
                        },
                    )
                    Spacer(Modifier.height(10.dp))
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Move to Secret Vault",
                            style = MaterialTheme.typography.titleSmall,
                            color = BrandColors.OnBackground,
                        )
                        Text(
                            when {
                                !vaultUnlocked -> "Unlock the vault in the Vault tab first."
                                uploadToVault ->
                                    "Encrypt after upload — stored as an opaque " +
                                        "file on the picked vault hosts below."
                                else -> "Encrypt after upload"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = BrandColors.Muted,
                        )
                    }
                    Switch(
                        checked = uploadToVault,
                        onCheckedChange = { if (vaultUnlocked) uploadToVault = it },
                        enabled = vaultUnlocked,
                    )
                }
                if (uploadToVault) {
                    Spacer(Modifier.height(10.dp))
                    com.imgvault.app.ui.vault.VaultHostPicker(
                        selected = vaultHostKeys,
                        plainBytes = if (item.isLinkOnly) 0L else item.sizeBytes,
                        onSelectedChange = { vaultHostKeys = it },
                    )
                }
                }
                Spacer(Modifier.height(16.dp))
                if (canUpload) {
                    Button(
                        onClick = {
                            if (saveAsLink) {
                                onSaveLink(title, collectionId, effectiveTags)
                            } else {
                                onUpload(
                                    orderedDestinations, title, uploadToVault,
                                    collectionId, collectionName, effectiveTags,
                                    vaultHostKeys,
                                )
                            }
                        },
                        enabled = if (saveAsLink) {
                            !savingLink
                        } else {
                            !refreshingSession && if (uploadToVault) {
                                com.imgvault.app.data.vault.vaultLegSelectionError(
                                    com.imgvault.app.data.vault.vaultLegPlans(
                                        vaultHostKeys,
                                        if (item.isLinkOnly) 0L else item.sizeBytes,
                                        com.imgvault.app.ui.vault.configuredVaultHosts(),
                                    ),
                                ) == null
                            } else {
                                pickedEnabled
                            }
                        },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BrandColors.Accent,
                            contentColor = BrandColors.OnAccent,
                            disabledContainerColor = BrandColors.Accent.copy(alpha = 0.4f),
                            disabledContentColor = BrandColors.OnAccent.copy(alpha = 0.6f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp),
                    ) {
                        Icon(
                            if (saveAsLink) Icons.Filled.Link else Icons.Filled.CloudUpload,
                            contentDescription = null,
                        )
                        Text(
                            when {
                                saveAsLink && savingLink -> "Saving link…"
                                saveAsLink -> "Save link"
                                refreshingSession -> "Refreshing session…"
                                else -> "Upload"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.End,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TextButton(onClick = onDelete) { Text("Delete", color = StatusBad) }
                    TextButton(onClick = onDismiss) { Text("Close") }
                }
                Text(
                    if (saveAsLink) {
                        "The preview is scraped from the page; if it has none, " +
                            "the link still saves and the tile retries later."
                    } else {
                        "The upload runs in the background and keeps going even " +
                            "if the app is closed."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Faint,
                )
            }
        }
    }
}

/** one half of the Download media / Save as link mode pick */
@Composable
private fun ModeChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) {
            BrandColors.DeepPurple.copy(alpha = 0.45f)
        } else {
            BrandColors.OnBackground.copy(alpha = 0.04f)
        },
        modifier = modifier
            .border(
                1.dp,
                if (selected) BrandColors.Accent else BrandColors.OnBackground.copy(alpha = 0.09f),
                RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleSmall,
            color = if (selected) BrandColors.OnBackground else BrandColors.Muted,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

/** "Shared link · instagram.com/reel/… · video" / "photo.jpg · 2.1 MB · image" */
private fun sheetSubtitle(item: QueuedUpload): String {
    return if (item.isLinkOnly) {
        val url = item.sourceText.trim().ifEmpty { item.fileName }
        val short = url.removePrefix("https://").removePrefix("http://")
            .removePrefix("www.")
        "Shared link · ${short.take(48)}"
    } else {
        val kind = uploadKindOf(item.mimeType, item.fileName)
        "${item.fileName} · ${formatSize(item.sizeBytes)} · ${kind.label.lowercase()}"
    }
}

/**
 * One host row in the sheet: letter tile, name, capability line (or
 * the greyed reason), checkbox (multi-host, parity #7). A greyed
 * host is visibly dimmed whole — tile, text and box — never hidden.
 */
@Composable
private fun DestinationRow(
    option: DestinationOption,
    selected: Boolean,
    selectable: Boolean,
    onSelect: () -> Unit,
) {
    val greyed = !option.enabled
    val isSelected = selected && option.enabled
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (isSelected) {
            BrandColors.DeepPurple.copy(alpha = 0.45f)
        } else {
            BrandColors.OnBackground.copy(alpha = 0.04f)
        },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .border(
                1.dp,
                if (isSelected) BrandColors.Accent else BrandColors.OnBackground.copy(alpha = 0.09f),
                RoundedCornerShape(18.dp),
            )
            .clickable(enabled = selectable, onClick = onSelect),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            HostTile(hostKey = option.destination.hostKey, greyed = greyed)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    option.label,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (greyed) BrandColors.Faint else BrandColors.OnBackground,
                )
                Text(
                    option.disabledReason ?: option.capabilityLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (greyed) BrandColors.Faint.copy(alpha = 0.8f) else BrandColors.Muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Checkbox(
                checked = isSelected,
                onCheckedChange = { if (selectable) onSelect() },
                enabled = selectable,
                colors = CheckboxDefaults.colors(
                    checkedColor = BrandColors.Accent,
                    uncheckedColor = BrandColors.Faint,
                    disabledCheckedColor = BrandColors.Faint,
                    disabledUncheckedColor = BrandColors.Faint.copy(alpha = 0.5f),
                ),
            )
        }
    }
}

/**
 * Collection + tag pick for the destination sheet (parity #8) —
 * the extension upload modal's picker: existing collections with
 * an inline create, tag chips with existing-tag suggestions and
 * free entry. A failed collections load is named in the sheet and
 * the pick stays usable (None / the row's stored pick) — never a
 * silently empty list pretending no collections exist. A failed
 * create is named too, and nothing is selected on failure.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun CollectionTagPick(
    collectionId: String,
    collectionName: String,
    onCollectionPicked: (String, String) -> Unit,
    pickedTags: List<String>,
    onTagsChanged: (List<String>) -> Unit,
    newTagText: String,
    onNewTagTextChanged: (String) -> Unit,
    existingTags: List<com.imgvault.app.ui.gallery.GalleryFilter.TagCount>,
) {
    val scope = rememberCoroutineScope()
    var collections by remember {
        mutableStateOf<List<com.imgvault.app.data.collections.Collection>?>(null)
    }
    var collectionsError by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var newCollectionName by remember { mutableStateOf("") }
    var createError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        try {
            collections = ServiceLocator.collectionsRepository.listCollections()
        } catch (e: Exception) {
            collectionsError = "Collections could not be loaded: " +
                (e.message ?: e::class.java.simpleName)
        }
    }

    fun addTags(raw: String) {
        val added = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (added.isNotEmpty()) {
            onTagsChanged(com.imgvault.app.data.normalizeEditTags(pickedTags + added))
        }
        onNewTagTextChanged("")
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            "Collection",
            style = MaterialTheme.typography.labelLarge,
            color = BrandColors.Muted,
        )
        Spacer(Modifier.height(8.dp))
        Box {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = BrandColors.OnBackground.copy(alpha = 0.04f),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        BrandColors.OnBackground.copy(alpha = 0.09f),
                        RoundedCornerShape(16.dp),
                    )
                    .clickable { menuOpen = true },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                ) {
                    Icon(
                        Icons.Filled.Folder,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = when {
                            collectionId.isEmpty() -> "No collection"
                            collectionName.isNotBlank() -> collectionName
                            else -> "Collection picked"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = BrandColors.OnBackground,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Change",
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.AccentSoft,
                    )
                }
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("No collection") },
                    onClick = {
                        onCollectionPicked("", "")
                        menuOpen = false
                    },
                )
                collections.orEmpty().forEach { collection ->
                    DropdownMenuItem(
                        text = { Text("${collection.name} · ${collection.imageCount}") },
                        onClick = {
                            onCollectionPicked(collection.id, collection.name)
                            menuOpen = false
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("New collection…") },
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    onClick = {
                        creating = true
                        menuOpen = false
                    },
                )
            }
        }
        collectionsError?.let { error ->
            Spacer(Modifier.height(8.dp))
            Text(error, style = MaterialTheme.typography.bodySmall, color = StatusBad)
        }
        if (creating) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newCollectionName,
                    onValueChange = { newCollectionName = it },
                    label = { Text("New collection name") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = BrandColors.Accent,
                        unfocusedBorderColor = BrandColors.OnBackground.copy(alpha = 0.14f),
                        focusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                        unfocusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                        focusedTextColor = BrandColors.OnBackground,
                        unfocusedTextColor = BrandColors.OnBackground,
                        cursorColor = BrandColors.AccentSoft,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(10.dp))
                Button(
                    onClick = {
                        val name = newCollectionName.trim()
                        if (name.isEmpty()) {
                            createError = "A collection name is required."
                            return@Button
                        }
                        createError = null
                        scope.launch {
                            try {
                                val created = ServiceLocator.collectionsRepository
                                    .createCollection(name)
                                collections = (collections.orEmpty() + created)
                                    .sortedBy { it.name.lowercase() }
                                onCollectionPicked(created.id, created.name)
                                newCollectionName = ""
                                creating = false
                            } catch (e: Exception) {
                                createError = "Collection was not created: " +
                                    (e.message ?: e::class.java.simpleName)
                            }
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BrandColors.Accent,
                        contentColor = BrandColors.OnAccent,
                    ),
                ) {
                    Text("Create")
                }
            }
            createError?.let { error ->
                Spacer(Modifier.height(8.dp))
                Text(error, style = MaterialTheme.typography.bodySmall, color = StatusBad)
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            "Tags",
            style = MaterialTheme.typography.labelLarge,
            color = BrandColors.Muted,
        )
        Spacer(Modifier.height(8.dp))
        if (pickedTags.isNotEmpty()) {
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                pickedTags.forEach { tag ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = BrandColors.DeepPurple.copy(alpha = 0.45f),
                        modifier = Modifier
                            .border(1.dp, BrandColors.Accent, RoundedCornerShape(16.dp))
                            .clickable { onTagsChanged(pickedTags - tag) },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        ) {
                            Text(
                                tag,
                                style = MaterialTheme.typography.labelLarge,
                                color = BrandColors.OnBackground,
                            )
                            Icon(
                                Icons.Filled.Clear,
                                contentDescription = "Remove tag $tag",
                                tint = BrandColors.Muted,
                                modifier = Modifier
                                    .padding(start = 6.dp)
                                    .size(15.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newTagText,
                onValueChange = onNewTagTextChanged,
                label = { Text("Add a tag") },
                placeholder = { Text("comma separates several", color = BrandColors.Faint) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BrandColors.Accent,
                    unfocusedBorderColor = BrandColors.OnBackground.copy(alpha = 0.14f),
                    focusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                    unfocusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                    focusedTextColor = BrandColors.OnBackground,
                    unfocusedTextColor = BrandColors.OnBackground,
                    cursorColor = BrandColors.AccentSoft,
                ),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            OutlinedButton(
                onClick = { addTags(newTagText) },
                shape = RoundedCornerShape(16.dp),
            ) {
                Text("Add")
            }
        }
        // existing tags suggest themselves — tap adds, picked ones hide
        val suggestions = existingTags
            .filter { suggestion ->
                pickedTags.none { it.equals(suggestion.tag, ignoreCase = true) }
            }
            .take(12)
        if (suggestions.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                suggestions.forEach { suggestion ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = BrandColors.OnBackground.copy(alpha = 0.04f),
                        modifier = Modifier
                            .border(
                                1.dp,
                                BrandColors.OnBackground.copy(alpha = 0.09f),
                                RoundedCornerShape(16.dp),
                            )
                            .clickable { addTags(suggestion.tag) },
                    ) {
                        Text(
                            "#${suggestion.tag} · ${suggestion.count}",
                            style = MaterialTheme.typography.labelLarge,
                            color = BrandColors.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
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
