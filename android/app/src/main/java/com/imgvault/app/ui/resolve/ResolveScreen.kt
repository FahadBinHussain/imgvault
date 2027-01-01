package com.imgvault.app.ui.resolve

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.resolve.RESOLVE_HOST_ORDER
import com.imgvault.app.data.resolve.ResolveBucket
import com.imgvault.app.data.resolve.ResolveCandidate
import com.imgvault.app.data.resolve.ResolveEntry
import com.imgvault.app.data.resolve.ResolveHostResult
import com.imgvault.app.data.resolve.isPendingUploadItem
import com.imgvault.app.data.resolve.rankResolveCandidates
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.brokenHostRetryPlan
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.missingHostRetryConfigFromSettings
import com.imgvault.app.data.upload.missingHostRetryPlan
import com.imgvault.app.ui.common.BrandCard
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.HostTile
import com.imgvault.app.ui.common.PushedPageHeader
import com.imgvault.app.ui.gallery.openExternalUrl
import com.imgvault.app.ui.theme.BrandColors

private enum class ResolveFilter(val label: String) {
    ISSUES("All issues"),
    BROKEN("Broken"),
    MISSING("Missing"),
    ORPHAN("Orphans"),
    UNVERIFIED("Unverified"),
    UNSUPPORTED("Unsupported"),
    DISMISSED("Dismissed"),
    FOUND("Found"),
}

private fun ResolveFilter.matches(entry: ResolveEntry): Boolean = when (this) {
    ResolveFilter.ISSUES -> entry.bucket != ResolveBucket.FOUND &&
        entry.bucket != ResolveBucket.DISMISSED
    ResolveFilter.BROKEN -> entry.bucket == ResolveBucket.BROKEN
    ResolveFilter.MISSING -> entry.bucket == ResolveBucket.MISSING
    ResolveFilter.ORPHAN -> entry.bucket == ResolveBucket.ORPHAN
    ResolveFilter.UNVERIFIED -> entry.bucket == ResolveBucket.UNVERIFIED
    ResolveFilter.UNSUPPORTED -> entry.bucket == ResolveBucket.UNSUPPORTED
    ResolveFilter.DISMISSED -> entry.bucket == ResolveBucket.DISMISSED
    ResolveFilter.FOUND -> entry.bucket == ResolveBucket.FOUND
}

private fun bucketColor(bucket: ResolveBucket): Color = when (bucket) {
    ResolveBucket.FOUND -> BrandColors.Success
    ResolveBucket.BROKEN -> BrandColors.Error
    ResolveBucket.MISSING -> BrandColors.Warning
    ResolveBucket.ORPHAN -> BrandColors.Dot
    ResolveBucket.UNVERIFIED -> BrandColors.Muted
    ResolveBucket.UNSUPPORTED -> BrandColors.Warning
    ResolveBucket.DISMISSED -> BrandColors.Faint
}

private fun bucketLabel(bucket: ResolveBucket): String = when (bucket) {
    ResolveBucket.FOUND -> "Found"
    ResolveBucket.BROKEN -> "Broken"
    ResolveBucket.MISSING -> "Missing"
    ResolveBucket.ORPHAN -> "Orphan"
    ResolveBucket.UNVERIFIED -> "Unverified"
    ResolveBucket.UNSUPPORTED -> "Unsupported"
    ResolveBucket.DISMISSED -> "Dismissed"
}

private fun formatResolveBytes(bytes: Long?): String {
    if (bytes == null || bytes <= 0L) return ""
    val units = listOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return if (unit == 0) "$bytes B" else "%.1f %s".format(value, units[unit])
}

/**
 * Resolve / host integrity (parity #15): the extension's Resolve
 * page on the phone. Per-host live check, broken/missing/orphan
 * buckets with named reasons, re-upload through the missing-host
 * machinery, orphan link/delete fail-closed. Hosts whose orphans
 * cannot be enumerated say UNKNOWN — never a fake zero.
 */
@Composable
fun ResolveScreen(
    onBack: () -> Unit,
    onOpenItem: (String) -> Unit,
    viewModel: ResolveViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    var filter by remember { mutableStateOf(ResolveFilter.ISSUES) }
    var query by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ResolveEntry?>(null) }
    var removeTarget by remember { mutableStateOf<ResolveEntry?>(null) }
    var linkTarget by remember { mutableStateOf<ResolveEntry?>(null) }
    var resolveAllConfirm by remember { mutableStateOf(false) }

    val result = state.selectedResult
    val entries = remember(result, filter, query) {
        val needle = query.trim().lowercase()
        result?.entries.orEmpty().filter { entry ->
            filter.matches(entry) && (needle.isEmpty() ||
                entry.title.lowercase().contains(needle) ||
                entry.reason.lowercase().contains(needle) ||
                entry.codes.any { it.lowercase().contains(needle) } ||
                (entry.file?.path?.lowercase()?.contains(needle) == true))
        }
    }
    val retryConfig = remember(result?.checkedAtMs) {
        missingHostRetryConfigFromSettings()
    }

    BrandPageBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            PushedPageHeader(
                title = "Resolve",
                subtitle = "Host integrity — broken copies and orphan files, checked live",
                onBack = onBack,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = "Resolve actions",
                                tint = BrandColors.Muted,
                            )
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Check all hosts") },
                                enabled = !state.busy,
                                onClick = {
                                    menuOpen = false
                                    viewModel.checkAll()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Re-check ${hostLabel(state.selected.hostKey)}") },
                                enabled = !state.busy,
                                onClick = {
                                    menuOpen = false
                                    viewModel.check()
                                },
                            )
                        }
                    }
                },
            )

            // host chips with live counts (unchecked hosts say so)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (destination in RESOLVE_HOST_ORDER) {
                    val hostResult = state.results[destination]
                    val selected = destination == state.selected
                    val checking = state.checking == destination
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (selected) BrandColors.ChipSelected
                                else BrandColors.Surface,
                            )
                            .border(
                                1.dp,
                                if (selected) BrandColors.ChipSelected
                                else BrandColors.Outline,
                                RoundedCornerShape(14.dp),
                            )
                            .clickable(enabled = !state.busy) {
                                viewModel.select(destination)
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        HostTile(destination.hostKey, modifier = Modifier.size(30.dp))
                        Spacer(Modifier.height(4.dp))
                        Text(
                            hostLabel(destination.hostKey),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (selected) {
                                BrandColors.ChipSelectedText
                            } else {
                                BrandColors.OnBackground
                            },
                        )
                        Text(
                            when {
                                checking -> "checking…"
                                hostResult == null -> "not checked"
                                else -> "${hostResult.brokenCount} broken · " +
                                    if (hostResult.orphansKnown) {
                                        "${hostResult.orphanCount} orphan"
                                    } else {
                                        "orphans unknown"
                                    }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) {
                                BrandColors.ChipSelectedCount
                            } else {
                                BrandColors.Muted
                            },
                        )
                    }
                }
            }

            if (state.progress.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = BrandColors.AccentSoft,
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        state.progress,
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.AccentSoft,
                    )
                }
            }
            if (state.message.isNotEmpty()) {
                Banner(state.message, BrandColors.Success, Icons.Filled.CheckCircle)
            }
            if (state.error.isNotEmpty()) {
                Banner(state.error, BrandColors.Error, Icons.Filled.ErrorOutline)
            }

            if (result != null) {
                SummaryCard(
                    result = result,
                    busy = state.busy,
                    onResolveAll = { resolveAllConfirm = true },
                    onRecheck = { viewModel.check() },
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (candidate in ResolveFilter.entries) {
                    val count = result?.entries?.count { candidate.matches(it) }
                    val selected = candidate == filter
                    Text(
                        if (count == null) candidate.label else "${candidate.label} $count",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (selected) {
                            BrandColors.ChipSelectedText
                        } else {
                            BrandColors.Muted
                        },
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (selected) BrandColors.ChipSelected
                                else BrandColors.SurfaceVariant,
                            )
                            .clickable { filter = candidate }
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                singleLine = true,
                leadingIcon = {
                    Icon(Icons.Filled.Search, contentDescription = null)
                },
                placeholder = { Text("Search title, reason, code or path") },
            )

            when {
                result == null && state.checking == state.selected -> CenterNote(
                    "Checking ${hostLabel(state.selected.hostKey)} live…",
                )
                result == null -> CenterNote(
                    "${hostLabel(state.selected.hostKey)} has not been checked yet. " +
                        "Tap Re-check — nothing here is assumed healthy.",
                )
                entries.isEmpty() -> CenterNote(
                    when {
                        query.isNotBlank() -> "No ${filter.label.lowercase()} rows match \"$query\"."
                        filter == ResolveFilter.ORPHAN && !result.orphansKnown ->
                            result.orphanNote
                        filter == ResolveFilter.ISSUES ->
                            "No issues on ${hostLabel(state.selected.hostKey)} in the " +
                                "last live check." +
                                if (result.orphanNote.isNotEmpty()) {
                                    "\n${result.orphanNote}"
                                } else {
                                    ""
                                }
                        else -> "No ${filter.label.lowercase()} rows on " +
                            "${hostLabel(state.selected.hostKey)} in the last live check."
                    },
                )
                else -> LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(entries, key = { "${it.bucket}-${it.key}" }) { entry ->
                        EntryCard(
                            entry = entry,
                            busy = state.busy,
                            busyThis = state.busyKey == entry.key,
                            retryReason = retryIneligibleReason(entry, retryConfig),
                            onOpenItem = { entry.item?.let { onOpenItem(it.id) } },
                            onReupload = { viewModel.reupload(context, entry) },
                            onRemoveReference = { removeTarget = entry },
                            onAddToGallery = { viewModel.addOrphanToGallery(entry) },
                            onLink = { linkTarget = entry },
                            onDelete = { deleteTarget = entry },
                            onDismiss = { viewModel.setDismissed(entry, true) },
                            onUndismiss = { viewModel.setDismissed(entry, false) },
                            onOpenHost = {
                                val url = entry.file?.url.orEmpty()
                                if (url.startsWith("http")) {
                                    openExternalUrl(context, url)
                                }
                            },
                        )
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    deleteTarget?.let { entry ->
        val file = entry.file
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete orphan file?") },
            text = {
                Text(
                    "\"${file?.displayName}\" on ${hostLabel(entry.destination.hostKey)} " +
                        "is not referenced by any library, vault or trash row in the " +
                        "last check. The reference set is re-proven from fresh rows " +
                        "before the delete call." +
                        if (entry.destination == UploadDestination.TERABOX) {
                            " TeraBox deletes move the file to the recycle bin."
                        } else {
                            " This cannot be undone."
                        },
                )
            },
            confirmButton = {
                Button(onClick = {
                    deleteTarget = null
                    viewModel.deleteOrphan(entry)
                }) { Text("Delete orphan") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
        )
    }

    removeTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("Remove dead reference?") },
            text = {
                Text(
                    "The ${hostLabel(entry.destination.hostKey)} reference on " +
                        "\"${entry.title}\" is removed from the library row. The " +
                        "host file itself is NOT deleted — if it still exists it " +
                        "will show as an orphan on the next check. The row then " +
                        "counts as missing this host.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    removeTarget = null
                    viewModel.removeDeadReference(entry)
                }) { Text("Remove reference") }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text("Cancel") }
            },
        )
    }

    if (resolveAllConfirm) {
        val count = result?.let { it.brokenCount + it.missingCount } ?: 0
        AlertDialog(
            onDismissRequest = { resolveAllConfirm = false },
            title = { Text("Resolve all on ${hostLabel(state.selected.hostKey)}?") },
            text = {
                Text(
                    "$count broken + missing rows are re-uploaded one by one " +
                        "from their surviving copies. Failures and ineligible " +
                        "rows are counted with reasons, never hidden. Large " +
                        "files can take a while — keep the app open.",
                )
            },
            confirmButton = {
                Button(onClick = {
                    resolveAllConfirm = false
                    viewModel.resolveAll(context)
                }) { Text("Resolve all") }
            },
            dismissButton = {
                TextButton(onClick = { resolveAllConfirm = false }) { Text("Cancel") }
            },
        )
    }

    linkTarget?.let { entry ->
        LinkOrphanDialog(
            entry = entry,
            allItems = state.allItems,
            onDismiss = { linkTarget = null },
            onLink = { candidate ->
                linkTarget = null
                viewModel.linkOrphan(entry, candidate)
            },
        )
    }
}

private fun retryIneligibleReason(
    entry: ResolveEntry,
    config: com.imgvault.app.data.upload.MissingHostRetryConfig,
): String {
    val item = entry.item ?: return ""
    if (entry.bucket != ResolveBucket.BROKEN && entry.bucket != ResolveBucket.MISSING) {
        return ""
    }
    val plan = if (entry.bucket == ResolveBucket.BROKEN) {
        brokenHostRetryPlan(item, entry.destination, config)
    } else {
        missingHostRetryPlan(item, entry.destination, config)
    }
    return if (plan.eligible) "" else plan.reason
}

@Composable
private fun Banner(text: String, color: Color, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(BrandColors.Surface)
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@Composable
private fun CenterNote(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Muted,
        )
    }
}

@Composable
private fun SummaryCard(
    result: ResolveHostResult,
    busy: Boolean,
    onResolveAll: () -> Unit,
    onRecheck: () -> Unit,
) {
    BrandCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HostTile(result.destination.hostKey, modifier = Modifier.size(34.dp))
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        hostLabel(result.destination.hostKey),
                        style = MaterialTheme.typography.titleMedium,
                        color = BrandColors.OnBackground,
                    )
                    Text(
                        if (result.listedCount == null) {
                            "Account files cannot be listed via this host's API"
                        } else {
                            "${result.listedCount} files listed live"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Muted,
                    )
                }
                IconButton(onClick = onRecheck, enabled = !busy) {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = "Re-check host",
                        tint = BrandColors.AccentSoft,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CountPill("Found", result.foundCount, ResolveBucket.FOUND)
                CountPill("Broken", result.brokenCount, ResolveBucket.BROKEN)
                CountPill("Missing", result.missingCount, ResolveBucket.MISSING)
                if (result.orphansKnown) {
                    CountPill("Orphans", result.orphanCount, ResolveBucket.ORPHAN)
                } else {
                    Text(
                        "Orphans unknown",
                        style = MaterialTheme.typography.labelMedium,
                        color = BrandColors.Dot,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(BrandColors.Dot.copy(alpha = 0.14f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
                CountPill("Unverified", result.unverifiedCount, ResolveBucket.UNVERIFIED)
                if (result.unsupportedCount > 0) {
                    CountPill("Unsupported", result.unsupportedCount, ResolveBucket.UNSUPPORTED)
                }
                if (result.dismissedCount > 0) {
                    CountPill("Dismissed", result.dismissedCount, ResolveBucket.DISMISSED)
                }
            }
            if (result.excludedNonRootCount > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${result.excludedNonRootCount} unreferenced files sit outside " +
                        "the TeraBox root folder — excluded from orphans, never " +
                        "deletable or addable to the gallery here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                )
            }
            if (result.orphanNote.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = BrandColors.Warning,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        result.orphanNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Warning,
                    )
                }
            }
            val resolvable = result.brokenCount + result.missingCount
            if (resolvable > 0) {
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onResolveAll,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Resolve all broken + missing ($resolvable)")
                }
            }
        }
    }
}

@Composable
private fun CountPill(label: String, count: Int, bucket: ResolveBucket) {
    val color = bucketColor(bucket)
    Text(
        "$label $count",
        style = MaterialTheme.typography.labelMedium,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun EntryCard(
    entry: ResolveEntry,
    busy: Boolean,
    busyThis: Boolean,
    retryReason: String,
    onOpenItem: () -> Unit,
    onReupload: () -> Unit,
    onRemoveReference: () -> Unit,
    onAddToGallery: () -> Unit,
    onLink: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
    onUndismiss: () -> Unit,
    onOpenHost: () -> Unit,
) {
    val color = bucketColor(entry.bucket)
    BrandCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        entry.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = BrandColors.OnBackground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = listOf(
                        entry.item?.mediaKind.orEmpty(),
                        formatResolveBytes(entry.file?.sizeBytes ?: entry.item?.fileSize),
                        entry.file?.folder.orEmpty(),
                        if (entry.file?.isSceneGroup == true) {
                            "scene + ${entry.file.textureFiles.size} texture"
                        } else {
                            ""
                        },
                    ).filter { it.isNotEmpty() }.joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = BrandColors.Faint,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    bucketLabel(entry.bucket),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = color,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(color.copy(alpha = 0.14f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                entry.reason,
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Muted,
            )
            val detail = (entry.codes + listOfNotNull(entry.file?.path?.takeIf { it.isNotEmpty() }))
                .distinct().joinToString(" · ")
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Faint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (retryReason.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    retryReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Warning,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (busyThis) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = BrandColors.AccentSoft,
                        strokeWidth = 2.dp,
                    )
                }
                when (entry.bucket) {
                    ResolveBucket.BROKEN, ResolveBucket.MISSING -> {
                        Button(
                            onClick = onReupload,
                            enabled = !busy && retryReason.isEmpty(),
                        ) {
                            Text(
                                if (entry.bucket == ResolveBucket.BROKEN) {
                                    "Re-upload leg"
                                } else {
                                    "Add copy"
                                },
                            )
                        }
                        if (entry.bucket == ResolveBucket.BROKEN) {
                            OutlinedButton(onClick = onRemoveReference, enabled = !busy) {
                                Text("Remove dead reference")
                            }
                        }
                        OutlinedButton(onClick = onOpenItem, enabled = !busy) {
                            Text("Open item")
                        }
                    }
                    ResolveBucket.ORPHAN -> {
                        Button(onClick = onAddToGallery, enabled = !busy) {
                            Icon(
                                Icons.Filled.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Add to gallery")
                        }
                        OutlinedButton(onClick = onLink, enabled = !busy) {
                            Icon(
                                Icons.Filled.Link,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Link to item")
                        }
                        OutlinedButton(onClick = onDelete, enabled = !busy) {
                            Icon(
                                Icons.Filled.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Delete orphan")
                        }
                        if (entry.file?.url?.startsWith("http") == true) {
                            OutlinedButton(onClick = onOpenHost, enabled = !busy) {
                                Icon(
                                    Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("Open host")
                            }
                        }
                    }
                    ResolveBucket.UNSUPPORTED -> {
                        OutlinedButton(onClick = onDismiss, enabled = !busy) {
                            Text("Dismiss")
                        }
                        OutlinedButton(onClick = onOpenItem, enabled = !busy) {
                            Text("Open item")
                        }
                    }
                    ResolveBucket.DISMISSED -> {
                        OutlinedButton(onClick = onUndismiss, enabled = !busy) {
                            Text("Undismiss")
                        }
                        OutlinedButton(onClick = onOpenItem, enabled = !busy) {
                            Text("Open item")
                        }
                    }
                    ResolveBucket.UNVERIFIED, ResolveBucket.FOUND -> {
                        OutlinedButton(onClick = onOpenItem, enabled = !busy) {
                            Text("Open item")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkOrphanDialog(
    entry: ResolveEntry,
    allItems: List<MediaItem>,
    onDismiss: () -> Unit,
    onLink: (MediaItem) -> Unit,
) {
    val file = entry.file ?: return
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<ResolveCandidate?>(null) }
    val candidates = remember(file, allItems, query) {
        rankResolveCandidates(file, allItems, query)
    }

    picked?.let { candidate ->
        val item = candidate.item
        AlertDialog(
            onDismissRequest = { picked = null },
            title = { Text("Link orphan to this item?") },
            text = {
                Text(
                    "\"${file.displayName}\" becomes the " +
                        "${hostLabel(entry.destination.hostKey)} copy of " +
                        "\"${item.title.ifBlank { item.fileName }.ifBlank { item.id }}\"." +
                        (if (candidate.alreadyStored) {
                            " It already has a ${hostLabel(entry.destination.hostKey)} " +
                                "copy — linking overwrites that reference; the old " +
                                "host file is not deleted."
                        } else {
                            ""
                        }) +
                        (if (candidate.pending) {
                            " This item has a pending-upload reservation; linking " +
                                "clears it."
                        } else {
                            ""
                        }) +
                        (if (entry.destination == UploadDestination.TELEGRAM) {
                            " A Telegram orphan knows only its message id, so the " +
                                "copy records the post page with no file id — " +
                                "download/read-back stays unavailable until a re-upload."
                        } else {
                            ""
                        }),
                )
            },
            confirmButton = {
                Button(onClick = { onLink(item) }) { Text("Link orphan") }
            },
            dismissButton = {
                TextButton(onClick = { picked = null }) { Text("Back") }
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Link orphan to item") },
        text = {
            Column {
                Text(
                    "\"${file.displayName}\" on ${hostLabel(entry.destination.hostKey)}. " +
                        "Pending reservations and name matches rank first; " +
                        "nothing links without your pick.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    placeholder = { Text("Search items") },
                )
                Spacer(Modifier.height(10.dp))
                if (candidates.isEmpty()) {
                    Text(
                        "No compatible item matches. The orphan stays unlinked — " +
                            "delete it, or clear the search.",
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Warning,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(candidates, key = { it.item.id }) { candidate ->
                            CandidateRow(candidate) { picked = candidate }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun CandidateRow(candidate: ResolveCandidate, onPick: () -> Unit) {
    val item = candidate.item
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BrandColors.SurfaceVariant)
            .clickable(onClick = onPick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            item.title.ifBlank { item.fileName }.ifBlank { item.id },
            style = MaterialTheme.typography.titleSmall,
            color = BrandColors.OnBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val meta = listOf(
            item.mediaKind,
            formatResolveBytes(item.fileSize),
            if (candidate.pending) "pending upload" else "",
            if (candidate.alreadyStored) "already has this host" else "",
            candidate.reason,
        ).filter { it.isNotEmpty() }.joinToString(" · ")
        Text(
            meta,
            style = MaterialTheme.typography.bodySmall,
            color = if (candidate.alreadyStored) {
                BrandColors.Warning
            } else {
                BrandColors.Muted
            },
        )
        if (isPendingUploadItem(item)) {
            Text(
                "Linking clears the pending-upload reservation.",
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Faint,
            )
        }
    }
}
