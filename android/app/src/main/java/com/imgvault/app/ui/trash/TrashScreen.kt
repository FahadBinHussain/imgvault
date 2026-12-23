package com.imgvault.app.ui.trash

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.trash.TrashLogic
import com.imgvault.app.ui.common.BrandCard
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.PushedPageHeader
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.data.editCreationDateText
import com.imgvault.app.ui.common.BulkProgressDialog
import com.imgvault.app.ui.gallery.GalleryFilter
import com.imgvault.app.ui.gallery.detailChips
import com.imgvault.app.ui.gallery.detailFileRows
import com.imgvault.app.ui.gallery.detailHostCopies
import com.imgvault.app.ui.gallery.detailSourceRows
import com.imgvault.app.ui.gallery.detailTechnicalRows
import com.imgvault.app.ui.gallery.formatDetailDate
import com.imgvault.app.ui.theme.BrandColors
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * The trash — the approved mockup (1.0.67): card rows with thumb,
 * deleted date, per-item restore/delete, Restore all + Empty trash
 * pinned at the bottom.
 *
 * NO days-left countdown: there is no auto-delete/retention rule
 * anywhere in the data (checked Dec 18 — extension, web and Android
 * all keep trashed rows until a manual permanent delete), so the
 * mockup's "28 days left" pill would be a fake. The row shows the
 * real deleted date instead; the header says items stay until
 * deleted forever.
 *
 * Restore puts the row back in the gallery (and back in the vault
 * when it shows vault provenance). Delete forever removes the host
 * copies first — the dialog says exactly which hosts will be
 * cleaned — and only then drops the row. A delete that fails keeps
 * the row here and says why.
 */
@Composable
fun TrashScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TrashViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val bulkProgress by viewModel.bulkProgress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf<MediaItem?>(null) }
    var confirmEmpty by remember { mutableStateOf(false) }
    var confirmRestoreAll by remember { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var kindFilter by remember { mutableStateOf(GalleryFilter.MEDIA_FILTER_ALL) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var detailItem by remember { mutableStateOf<MediaItem?>(null) }
    var confirmBulkDelete by remember { mutableStateOf(false) }
    var bulkTitle by remember { mutableStateOf("Working") }
    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }

    LaunchedEffect(Unit) { viewModel.load() }

    val items = (state as? TrashUiState.Ready)?.items.orEmpty()
    val visible = TrashFilter.apply(items, query, kindFilter)
    val kindCounts = TrashFilter.kindCounts(items, query)

    BrandPageBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            PushedPageHeader(
                title = "Trash",
                subtitle = if (items.isEmpty()) {
                    "Deleted items stay here until deleted forever"
                } else {
                    "${items.size} item${if (items.size == 1) "" else "s"} · " +
                        "stay until deleted forever"
                },
                onBack = onBack,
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
                                text = { Text("Restore all") },
                                enabled = items.isNotEmpty() && !busy,
                                onClick = {
                                    overflowOpen = false
                                    confirmRestoreAll = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Empty trash") },
                                enabled = items.isNotEmpty() && !busy,
                                onClick = {
                                    overflowOpen = false
                                    confirmEmpty = true
                                },
                            )
                        }
                    }
                },
            )
            when (val current = state) {
                TrashUiState.Loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = BrandColors.Accent)
                }

                is TrashUiState.Failed -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "The trash could not be loaded",
                        style = MaterialTheme.typography.titleMedium,
                        color = BrandColors.OnBackground,
                    )
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = StatusBad,
                    )
                    Button(onClick = { viewModel.load() }) { Text("Retry") }
                }

                is TrashUiState.Ready -> {
                    current.notice?.let { notice ->
                        Text(
                            text = notice,
                            style = MaterialTheme.typography.bodyMedium,
                            color = BrandColors.Muted,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        )
                    }
                    if (current.items.isNotEmpty()) {
                        TrashSearchAndChips(
                            query = query,
                            onQueryChange = { next ->
                                query = next
                                selectedIds = TrashFilter.pruneSelection(
                                    selectedIds,
                                    TrashFilter.apply(items, next, kindFilter),
                                )
                            },
                            kindFilter = kindFilter,
                            kindCounts = kindCounts,
                            onKindChange = { next ->
                                kindFilter = next
                                selectedIds = TrashFilter.pruneSelection(
                                    selectedIds,
                                    TrashFilter.apply(items, query, next),
                                )
                            },
                            selectionMode = selectionMode,
                            selectedCount = selectedIds.size,
                            visibleCount = visible.size,
                            onToggleSelection = {
                                if (selectionMode) exitSelection() else selectionMode = true
                            },
                        )
                    }
                    if (current.items.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                Icons.Filled.Delete,
                                contentDescription = null,
                                tint = BrandColors.AccentSoft,
                                modifier = Modifier.size(44.dp),
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = "Trash is empty",
                                style = MaterialTheme.typography.titleMedium,
                                color = BrandColors.OnBackground,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Deleted items stay here until you delete them forever.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = BrandColors.Muted,
                            )
                        }
                    } else if (visible.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = "Nothing in trash matches",
                                style = MaterialTheme.typography.titleMedium,
                                color = BrandColors.OnBackground,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Search and kind filter hide every trashed item.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = BrandColors.Muted,
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(
                                start = 20.dp,
                                end = 20.dp,
                                top = 10.dp,
                                bottom = 16.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            items(visible, key = { it.id }) { item ->
                                TrashRow(
                                    item = item,
                                    enabled = !busy,
                                    selectionMode = selectionMode,
                                    selected = item.id in selectedIds,
                                    onOpen = {
                                        if (selectionMode) {
                                            selectedIds = TrashFilter
                                                .toggleSelection(selectedIds, item.id)
                                        } else {
                                            detailItem = item
                                        }
                                    },
                                    onLongPress = {
                                        selectionMode = true
                                        selectedIds = selectedIds + item.id
                                    },
                                    onRestore = { viewModel.restore(item.id) },
                                    onDelete = { confirmDelete = item },
                                )
                            }
                        }
                        // pinned actions: bulk pair in select mode,
                        // the mockup's Restore all / Empty trash otherwise
                        if (selectionMode) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                            ) {
                                Button(
                                    onClick = {
                                        bulkTitle = "Restoring"
                                        viewModel.restoreSelected(
                                            visible.filter { it.id in selectedIds },
                                        ) { exitSelection() }
                                    },
                                    enabled = selectedIds.isNotEmpty() && !busy,
                                    shape = RoundedCornerShape(18.dp),
                                    modifier = Modifier.weight(1f).height(54.dp),
                                ) {
                                    Text("Restore", style = MaterialTheme.typography.titleSmall)
                                }
                                Button(
                                    onClick = { confirmBulkDelete = true },
                                    enabled = selectedIds.isNotEmpty() && !busy,
                                    shape = RoundedCornerShape(18.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = BrandColors.ErrorContainer,
                                        contentColor = BrandColors.Error,
                                    ),
                                    modifier = Modifier.weight(1f).height(54.dp),
                                ) {
                                    Text("Delete forever", style = MaterialTheme.typography.titleSmall)
                                }
                                TextButton(onClick = { exitSelection() }) { Text("Done") }
                            }
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                            ) {
                                Button(
                                    onClick = { confirmRestoreAll = true },
                                    enabled = !busy,
                                    shape = RoundedCornerShape(18.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = BrandColors.OnBackground.copy(alpha = 0.08f),
                                        contentColor = BrandColors.OnBackground,
                                        disabledContainerColor = BrandColors.OnBackground.copy(alpha = 0.04f),
                                        disabledContentColor = BrandColors.Faint,
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(54.dp)
                                        .border(
                                            1.dp,
                                            BrandColors.OnBackground.copy(alpha = 0.12f),
                                            RoundedCornerShape(18.dp),
                                        ),
                                ) {
                                    Text("Restore all", style = MaterialTheme.typography.titleSmall)
                                }
                                Button(
                                    onClick = { confirmEmpty = true },
                                    enabled = !busy,
                                    shape = RoundedCornerShape(18.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = BrandColors.ErrorContainer,
                                        contentColor = BrandColors.Error,
                                        disabledContainerColor = BrandColors.ErrorContainer.copy(alpha = 0.4f),
                                        disabledContentColor = BrandColors.Error.copy(alpha = 0.5f),
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(54.dp)
                                        .border(
                                            1.dp,
                                            BrandColors.Error.copy(alpha = 0.35f),
                                            RoundedCornerShape(18.dp),
                                        ),
                                ) {
                                    Text("Empty trash", style = MaterialTheme.typography.titleSmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    detailItem?.let { item ->
        TrashDetail(
            item = item,
            busy = busy,
            onBack = { detailItem = null },
            onRestore = {
                viewModel.restore(item.id)
                detailItem = null
            },
            onDelete = { confirmDelete = item },
            onSaveCreationDate = { date ->
                viewModel.saveCreationDate(item, date) { saved ->
                    detailItem = saved
                }
            },
        )
    }

    bulkProgress?.let { progress ->
        BulkProgressDialog(title = bulkTitle, progress = progress)
    }

    if (confirmBulkDelete) {
        val selected = visible.filter { it.id in selectedIds }
        AlertDialog(
            onDismissRequest = { if (!busy) confirmBulkDelete = false },
            title = { Text("Delete ${selected.size} items forever?") },
            text = {
                Text(
                    "Host copies are deleted first, item by item. " +
                        "An item whose host delete fails stays in trash " +
                        "and is named in the result; the rest still run. " +
                        "This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            val needsTeraBox = TrashFilter.needsTeraBoxRefresh(selected)
                            if (needsTeraBox) {
                                val refresher = ServiceLocator.teraBoxSessionRefresher
                                if (refresher.needsPageContext(11L * 60 * 60 * 1000)) {
                                    runCatching { refresher.refresh(context) }
                                }
                            }
                            bulkTitle = "Deleting forever"
                            viewModel.deleteSelectedForever(selected) {
                                exitSelection()
                            }
                            confirmBulkDelete = false
                        }
                    },
                ) { Text("Delete forever") }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = { confirmBulkDelete = false },
                ) { Text("Cancel") }
            },
        )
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
                            // WebView — the same pattern as the upload sheet.
                            if (TrashFilter.needsTeraBoxRefresh(listOf(item))) {
                                val refresher = ServiceLocator.teraBoxSessionRefresher
                                if (refresher.needsPageContext(11L * 60 * 60 * 1000)) {
                                    runCatching { refresher.refresh(context) }
                                }
                            }
                            viewModel.deleteForever(item.id)
                            confirmDelete = null
                            detailItem = null
                        }
                    },
                ) { Text("Delete forever") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }

    if (confirmRestoreAll) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmRestoreAll = false },
            title = { Text("Restore everything?") },
            text = {
                Text(
                    text = "All ${items.size} trashed item${if (items.size == 1) "" else "s"} " +
                        "go back to the gallery (vault items back to the vault).",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        viewModel.restoreAll()
                        confirmRestoreAll = false
                    },
                ) { Text("Restore all") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmRestoreAll = false }) {
                    Text("Cancel")
                }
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

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TrashRow(
    item: MediaItem,
    enabled: Boolean,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onOpen: () -> Unit = {},
    onLongPress: () -> Unit = {},
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    BrandCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    enabled = enabled,
                    onClick = onOpen,
                    onLongClick = onLongPress,
                )
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode) {
                Icon(
                    imageVector = if (selected) {
                        Icons.Filled.CheckCircle
                    } else {
                        Icons.Filled.RadioButtonUnchecked
                    },
                    contentDescription = if (selected) "Selected" else "Not selected",
                    tint = if (selected) BrandColors.AccentSoft else BrandColors.Muted,
                    modifier = Modifier.size(24.dp),
                )
            }
            val thumb = item.tileImageCandidates("imgbb").firstOrNull().orEmpty()
                .ifEmpty { item.linkPreviewImage() }
            if (thumb.isNotEmpty()) {
                AsyncImage(
                    model = thumb,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(BrandColors.SurfaceVariant),
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = BrandColors.SurfaceVariant,
                    modifier = Modifier.size(56.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            when {
                                item.isLink -> Icons.Filled.Link
                                item.isVideo -> Icons.Filled.PlayArrow
                                else -> Icons.Filled.Image
                            },
                            contentDescription = null,
                            tint = BrandColors.AccentSoft,
                        )
                    }
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = item.title.ifBlank { item.fileName.ifBlank { item.id } },
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Deleted ${formatDetailDate(item.deletedAt)}" +
                        (item.fileSize?.let { " · ${formatSize(it)}" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TrashActionButton(
                icon = Icons.Filled.Restore,
                description = "Restore",
                enabled = enabled,
                onClick = onRestore,
            )
            TrashActionButton(
                icon = Icons.Filled.Delete,
                description = "Delete forever",
                enabled = enabled,
                danger = true,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun TrashActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(13.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.06f),
        modifier = Modifier
            .size(42.dp)
            .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(13.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = description,
                tint = when {
                    !enabled -> BrandColors.Faint
                    danger -> BrandColors.Error
                    else -> BrandColors.OnBackground
                },
                modifier = Modifier.size(19.dp),
            )
        }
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

/** search pill + kind chips + select toggle (parity #29) */
@Composable
private fun TrashSearchAndChips(
    query: String,
    onQueryChange: (String) -> Unit,
    kindFilter: String,
    kindCounts: Map<String, Int>,
    onKindChange: (String) -> Unit,
    selectionMode: Boolean,
    selectedCount: Int,
    visibleCount: Int,
    onToggleSelection: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(25.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.06f),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(25.dp)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp),
        ) {
            Icon(
                Icons.Filled.Search,
                contentDescription = null,
                tint = BrandColors.AccentSoft,
                modifier = Modifier.size(20.dp),
            )
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                placeholder = { Text("Search trash…", color = BrandColors.Faint) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedTextColor = BrandColors.OnBackground,
                    unfocusedTextColor = BrandColors.OnBackground,
                    cursorColor = BrandColors.AccentSoft,
                ),
                modifier = Modifier.weight(1f),
            )
            if (query.isNotEmpty()) {
                Icon(
                    Icons.Filled.Clear,
                    contentDescription = "Clear the search",
                    tint = BrandColors.Muted,
                    modifier = Modifier
                        .size(20.dp)
                        .clickable { onQueryChange("") },
                )
            }
        }
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 4.dp),
    ) {
        val labels = mapOf(
            GalleryFilter.MEDIA_FILTER_ALL to "All",
            "image" to "Images",
            "video" to "Videos",
            "audio" to "Audio",
            "link" to "Links",
            "scene" to "Scenes",
        )
        GalleryFilter.MEDIA_FILTERS.forEach { kind ->
            val selected = kindFilter == kind
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (selected) {
                    BrandColors.ChipSelected
                } else {
                    BrandColors.OnBackground.copy(alpha = 0.055f)
                },
                modifier = Modifier
                    .border(
                        1.dp,
                        if (selected) {
                            BrandColors.ChipSelected
                        } else {
                            BrandColors.OnBackground.copy(alpha = 0.09f)
                        },
                        RoundedCornerShape(20.dp),
                    )
                    .clickable { onKindChange(kind) },
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = labels[kind] ?: kind,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) {
                            BrandColors.ChipSelectedText
                        } else {
                            BrandColors.Muted
                        },
                    )
                    Text(
                        text = (kindCounts[kind] ?: 0).toString(),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) {
                            BrandColors.ChipSelectedCount
                        } else {
                            BrandColors.Faint
                        },
                    )
                }
            }
        }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 2.dp),
    ) {
        Text(
            text = if (selectionMode) {
                "$selectedCount selected"
            } else {
                "$visibleCount shown"
            },
            style = MaterialTheme.typography.labelLarge,
            color = BrandColors.Muted,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onToggleSelection) {
            Text(if (selectionMode) "Done" else "Select")
        }
    }
}

/**
 * Trash detail (parity #30): preview + the detail field set,
 * read-only, with Restore / Delete forever and the extension's
 * one trashed-row edit — creation date. A vault-provenance item
 * keeps its plaintext blank; the screen says so instead of
 * inventing fields, and its creation date lives inside the
 * encrypted metadata, so the edit is refused there.
 */
@Composable
private fun TrashDetail(
    item: MediaItem,
    busy: Boolean,
    onBack: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
    onSaveCreationDate: (String) -> Unit,
) {
    var dateText by remember(item.id, item.creationDate) {
        mutableStateOf(editCreationDateText(item.creationDate))
    }
    val wasVault = TrashLogic.wasVaultItem(item)
    BrandPageBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            PushedPageHeader(
                title = "Trashed item",
                subtitle = "Deleted ${formatDetailDate(item.deletedAt)}",
                onBack = onBack,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Spacer(Modifier.height(4.dp))
                val preview = item.tileImageCandidates("imgbb").firstOrNull().orEmpty()
                    .ifEmpty { item.linkPreviewImage() }
                    .ifEmpty { item.textureUrl }
                if (preview.isNotEmpty()) {
                    AsyncImage(
                        model = preview,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(BrandColors.SurfaceVariant),
                    )
                } else {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = BrandColors.SurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(20.dp),
                            ) {
                                Icon(
                                    when {
                                        item.isLink -> Icons.Filled.Link
                                        item.isVideo -> Icons.Filled.PlayArrow
                                        else -> Icons.Filled.Image
                                    },
                                    contentDescription = null,
                                    tint = BrandColors.AccentSoft,
                                    modifier = Modifier.size(40.dp),
                                )
                                Text(
                                    text = if (wasVault) {
                                        "Vault item — preview and fields stay encrypted in trash"
                                    } else {
                                        "No preview image stored"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = BrandColors.Muted,
                                )
                            }
                        }
                    }
                }
                Text(
                    text = item.title.ifBlank { item.fileName.ifBlank { item.id } },
                    style = MaterialTheme.typography.headlineSmall,
                    color = BrandColors.OnBackground,
                )
                if (item.description.isNotBlank()) {
                    Text(
                        text = item.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrandColors.Muted,
                    )
                }
                Text(
                    text = detailChips(item).joinToString(" · "),
                    style = MaterialTheme.typography.labelLarge,
                    color = BrandColors.AccentSoft,
                )
                if (item.tags.isNotEmpty()) {
                    Text(
                        text = item.tags.joinToString("  ") { "#$it" },
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.Muted,
                    )
                }
                val hostCopies = detailHostCopies(item)
                if (hostCopies.isNotEmpty()) {
                    TrashDetailCard("Host copies") {
                        hostCopies.forEach { copy ->
                            TrashDetailRow(copy.label, copy.statusLine, copy.detailLine)
                        }
                    }
                }
                val sourceRows = detailSourceRows(item)
                if (sourceRows.isNotEmpty()) {
                    TrashDetailCard("Source") {
                        sourceRows.forEach { row ->
                            TrashDetailRow(row.label, row.value, row.note)
                        }
                    }
                }
                TrashDetailCard("File & dates") {
                    TrashDetailRow("Deleted", formatDetailDate(item.deletedAt))
                    detailFileRows(item).forEach { row ->
                        TrashDetailRow(row.label, row.value, row.note)
                    }
                }
                TrashDetailCard("Technical") {
                    detailTechnicalRows(item).forEach { row ->
                        TrashDetailRow(row.label, row.value, row.note)
                    }
                }
                TrashDetailCard("Creation date") {
                    if (wasVault) {
                        Text(
                            text = "This item came from the vault — its creation " +
                                "date is inside the encrypted metadata and " +
                                "cannot be edited in trash.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = BrandColors.Muted,
                            modifier = Modifier.padding(14.dp),
                        )
                    } else {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = dateText,
                                onValueChange = { dateText = it },
                                singleLine = true,
                                label = { Text("Creation date (yyyy-MM-dd, blank clears)") },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                onClick = { onSaveCreationDate(dateText) },
                                enabled = !busy,
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Text("Save creation date")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            ) {
                Button(
                    onClick = onRestore,
                    enabled = !busy,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.weight(1f).height(54.dp),
                ) {
                    Icon(Icons.Filled.Restore, contentDescription = null)
                    Spacer(Modifier.size(8.dp))
                    Text("Restore", style = MaterialTheme.typography.titleSmall)
                }
                Button(
                    onClick = onDelete,
                    enabled = !busy,
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BrandColors.ErrorContainer,
                        contentColor = BrandColors.Error,
                    ),
                    modifier = Modifier.weight(1f).height(54.dp),
                ) {
                    Icon(Icons.Filled.Delete, contentDescription = null)
                    Spacer(Modifier.size(8.dp))
                    Text("Delete forever", style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
private fun TrashDetailCard(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = BrandColors.OnBackground,
        )
        BrandCard { Column { content() } }
    }
}

@Composable
private fun TrashDetailRow(label: String, value: String, note: String = "") {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Faint,
            modifier = Modifier.weight(0.38f),
        )
        Column(modifier = Modifier.weight(0.62f)) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = BrandColors.OnBackground,
            )
            if (note.isNotEmpty()) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Faint,
                )
            }
        }
    }
}
