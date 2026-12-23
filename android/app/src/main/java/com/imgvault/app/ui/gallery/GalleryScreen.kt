@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.gallery

import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import com.imgvault.app.R
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.coroutines.runCatchingCancellable
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.core.time.isoDayOf
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.share.CreatedShareLink
import com.imgvault.app.ui.share.ShareLinkDialog
import com.imgvault.app.ui.common.BulkProgressDialog
import com.imgvault.app.ui.common.BulkSummaryDialog
import com.imgvault.app.ui.common.ViewModeToggle
import com.imgvault.app.ui.grid.JustifiedGrid
import com.imgvault.app.ui.grid.ListFeed
import com.imgvault.app.ui.grid.buildGrid
import com.imgvault.app.ui.grid.buildListEntries
import com.imgvault.app.ui.grid.entryIndexOfKey
import com.imgvault.app.ui.grid.KindBadge
import com.imgvault.app.ui.grid.TileFallback
import com.imgvault.app.ui.grid.VideoBadge
import com.imgvault.app.ui.grid.VideoPlaceholder
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.launch

/**
 * The gallery, in the approved 1.0.62 design: brand-purple header with
 * the bolt mark, search pill, kind chips with counts, sort row, and
 * the justified grid — every tile in its item's original aspect —
 * under date headers. Vault, Queue and
 * Settings live in the floating bottom navigation (MainActivity);
 * Collections, Trash and App update live in the overflow menu — every
 * destination the old seven-icon top bar held is still reachable.
 *
 * Behaviour is unchanged: Room-cache feed with delta sync, search,
 * the 7 sort modes, kind + collection filters, thumbnail resolution.
 * Select mode (the mockup's Select, long-press enters it too) adds
 * multi-select with bulk move-to-trash.
 */
@Composable
fun GalleryScreen(
    onOpenVault: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenUpdate: () -> Unit = {},
    onOpenQueue: () -> Unit = {},
    onOpenTrash: () -> Unit = {},
    onOpenCollections: () -> Unit = {},
    onOpenSharedLinks: () -> Unit = {},
    onOpenItem: (MediaItem) -> Unit,
    /** gallery intake queued a row — open the queue sheet on it (#5/#6) */
    onQueuedItem: (String) -> Unit = {},
    collectionId: String? = null,
    collectionName: String? = null,
    /** a detail tag tap opens the gallery scoped to that exact tag (parity #22) */
    tag: String? = null,
    modifier: Modifier = Modifier,
    viewModel: GalleryViewModel = viewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val totalCount by viewModel.totalCount.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val refreshError by viewModel.refreshError.collectAsStateWithLifecycle()
    val gridDensity by viewModel.gridDensity.collectAsStateWithLifecycle()
    val feedLayout by viewModel.feedLayout.collectAsStateWithLifecycle()
    val bulkProgress by viewModel.bulkProgress.collectAsStateWithLifecycle()
    val bulkSummary by viewModel.bulkSummary.collectAsStateWithLifecycle()
    val provider by viewModel.provider.collectAsStateWithLifecycle()
    val sortOrder by viewModel.sortOrder.collectAsStateWithLifecycle()
    val mediaFilter by viewModel.mediaFilter.collectAsStateWithLifecycle()
    val kindCounts by viewModel.kindCounts.collectAsStateWithLifecycle()
    val activeCollectionId by viewModel.collectionId.collectAsStateWithLifecycle()
    val activeCollectionName by viewModel.collectionName.collectAsStateWithLifecycle()
    val activeTag by viewModel.tagFilter.collectAsStateWithLifecycle()
    val tagCounts by viewModel.tagCounts.collectAsStateWithLifecycle()

    // A collection opens the gallery already scoped to it — the route
    // carries the id and the name, and the ViewModel holds the scope
    // (not a screen-local remember: Navigation Compose disposes this
    // screen off the top, and the scope must survive the back stack).
    LaunchedEffect(collectionId) {
        if (collectionId != null) {
            viewModel.setCollectionFilter(collectionId, collectionName ?: collectionId)
        }
    }

    // Same for a tag scope from a detail tag tap — the ViewModel
    // holds it, the banner below names it with its clear.
    LaunchedEffect(tag) {
        if (!tag.isNullOrBlank()) {
            viewModel.setTagFilter(tag)
        }
    }

    // Sync on every resume after the first; the "first" is tracked in
    // the ViewModel, because a remembered flag here is re-created on
    // every return. The sync only applies the delta, so the grid
    // never blanks on a return.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Keep the TeraBox session alive: when the gallery opens with a
    // stale jsToken, refresh it silently in a headless WebView before
    // the tiles mint fresh thumbnails, then reload.
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        val refresher = ServiceLocator.teraBoxSessionRefresher
        val staleAfterMs = 11L * 60 * 60 * 1000
        if (refresher.isTokenStale(staleAfterMs)) {
            val ok = runCatchingCancellable { refresher.refresh(context) }.getOrDefault(false)
            Log.i(
                "ImgVault",
                "terabox session auto-refresh on gallery open: ${if (ok) "fresh token" else "kept old token"}",
            )
            if (ok) viewModel.refresh()
        }
    }

    var sortMenuOpen by remember { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showTrashConfirm by remember { mutableStateOf(false) }
    var trashing by remember { mutableStateOf(false) }
    var trashError by remember { mutableStateOf<String?>(null) }
    var showVaultPicker by remember { mutableStateOf(false) }
    var bulkVaultHosts by remember { mutableStateOf<List<String>>(listOf("terabox")) }
    var bulkTitle by remember { mutableStateOf("Bulk action") }
    val scope = rememberCoroutineScope()
    var pasteOpen by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf<String?>(null) }
    var pasteBusy by remember { mutableStateOf(false) }
    var intakeBusy by remember { mutableStateOf(false) }
    var shareBusy by remember { mutableStateOf(false) }
    var createdShareLink by remember { mutableStateOf<CreatedShareLink?>(null) }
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
                result.queued.firstOrNull()?.let { onQueuedItem(it.id) }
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

    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(BrandColors.HeaderGlow, BrandColors.Background, BrandColors.BackgroundDeep),
                ),
            ),
    ) {
        // the mockup's violet glow behind the header
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(BrandColors.Accent.copy(alpha = 0.34f), Color.Transparent),
                        radius = 620f,
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            // header: bolt tile + title + count, sort + overflow only
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
            ) {
                // his REAL icon (nextgen-extension/public/icons/1.png,
                // copied byte-identical into drawable-nodpi) — never a
                // redrawn bolt (1.0.63: the mockup's generic FlashOn
                // glyph shipped in 1.0.62 and he called it out)
                Image(
                    painter = painterResource(R.drawable.imgvault_icon),
                    contentDescription = null,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(13.dp)),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "ImgVault",
                        style = MaterialTheme.typography.headlineSmall,
                        color = BrandColors.OnBackground,
                        maxLines = 1,
                    )
                    Text(
                        text = "$totalCount items · backed up",
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Muted,
                        maxLines = 1,
                    )
                }
                Box {
                    HeaderIconButton(
                        icon = Icons.Filled.Sort,
                        description = "Sort order",
                        onClick = { sortMenuOpen = true },
                    )
                    DropdownMenu(
                        expanded = sortMenuOpen,
                        onDismissRequest = { sortMenuOpen = false },
                    ) {
                        AppSettings.SORT_ORDERS.forEach { order ->
                            DropdownMenuItem(
                                text = { Text(AppSettings.sortLabel(order)) },
                                leadingIcon = if (order == sortOrder) {
                                    { Icon(Icons.Filled.Check, contentDescription = null) }
                                } else {
                                    null
                                },
                                onClick = {
                                    viewModel.setSortOrder(order)
                                    sortMenuOpen = false
                                },
                            )
                        }
                    }
                }
                Box {
                    HeaderIconButton(
                        icon = Icons.Filled.MoreVert,
                        description = "More",
                        onClick = { overflowOpen = true },
                    )
                    OverflowMenu(
                        expanded = overflowOpen,
                        onDismiss = { overflowOpen = false },
                        onAddFiles = {
                            overflowOpen = false
                            if (!intakeBusy) pickerLauncher.launch(arrayOf("*/*"))
                        },
                        onPasteUrl = {
                            overflowOpen = false
                            pasteError = null
                            pasteOpen = true
                        },
                        onOpenCollections = { overflowOpen = false; onOpenCollections() },
                        shareLabel = if (activeCollectionId != null) {
                            "Share collection"
                        } else {
                            "Share ${KIND_FILTER_LABELS[mediaFilter] ?: mediaFilter}"
                        },
                        shareBusy = shareBusy,
                        onShareView = {
                            overflowOpen = false
                            if (!shareBusy) {
                                shareBusy = true
                                scope.launch {
                                    try {
                                        val collectionIdForShare = activeCollectionId
                                        createdShareLink = if (collectionIdForShare != null) {
                                            ServiceLocator.shareLinksRepository.createCollectionLink(
                                                collectionIdForShare,
                                                activeCollectionName,
                                                mediaFilter,
                                            )
                                        } else {
                                            ServiceLocator.shareLinksRepository
                                                .createFilterLink(mediaFilter)
                                        }
                                    } catch (e: Exception) {
                                        Toast.makeText(
                                            context,
                                            "Share link failed: ${e.message ?: e::class.java.simpleName}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } finally {
                                        shareBusy = false
                                    }
                                }
                            }
                        },
                        onOpenSharedLinks = { overflowOpen = false; onOpenSharedLinks() },
                        onOpenTrash = { overflowOpen = false; onOpenTrash() },
                        onOpenUpdate = { overflowOpen = false; onOpenUpdate() },
                    )
                }
            }

            // search pill
            Surface(
                shape = RoundedCornerShape(25.dp),
                color = Color.White.copy(alpha = 0.07f),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 14.dp)
                    .height(50.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp),
                    modifier = Modifier.padding(horizontal = 18.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(20.dp),
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        if (query.isEmpty()) {
                            Text(
                                text = "Search photos, hosts, tags…",
                                style = TextStyle(fontSize = 15.5.sp),
                                color = BrandColors.Faint,
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = viewModel::setQuery,
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 15.5.sp,
                                color = BrandColors.OnBackground,
                            ),
                            cursorBrush = SolidColor(BrandColors.AccentSoft),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setQuery("") }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Filled.Clear,
                                contentDescription = "Clear the search",
                                tint = BrandColors.Muted,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        Box {
                            IconButton(onClick = { overflowOpen = true }, modifier = Modifier.size(32.dp)) {
                                Icon(
                                    imageVector = Icons.Filled.Tune,
                                    contentDescription = "Collections, trash and update",
                                    tint = BrandColors.Faint,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
            }

            // the collection scope, when one is active
            if (activeCollectionId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 12.dp, top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Filled.Folder, contentDescription = null, tint = BrandColors.AccentSoft)
                    Text(
                        text = "Viewing collection: ${activeCollectionName ?: activeCollectionId}",
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.OnBackground,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = viewModel::clearCollectionFilter) {
                        Text("Show all")
                    }
                }
            }

            // the tag scope, when one is active (parity #22) — named
            // loudly with its clear, never a silently narrowed grid
            if (activeTag != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 12.dp, top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Filled.LocalOffer, contentDescription = null, tint = BrandColors.AccentSoft)
                    Text(
                        text = "Viewing tag: $activeTag",
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.OnBackground,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = viewModel::clearTagFilter) {
                        Text("Show all")
                    }
                }
            }

            // kind chips with counts over the searched set
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 15.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                GalleryFilter.MEDIA_FILTERS.forEach { kind ->
                    KindChip(
                        label = KIND_FILTER_LABELS[kind] ?: kind,
                        count = kindCounts[kind] ?: 0,
                        selected = mediaFilter == kind,
                        onClick = { viewModel.setMediaFilter(kind) },
                    )
                }
            }

            // tag chips (parity #22): every real tag in scope with
            // its count, most-used first; tap scopes the grid to
            // that exact tag, tap again clears. No tags anywhere =
            // no row, never an invented catalogue.
            if (tagCounts.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tagCounts.forEach { tagCount ->
                        val selected = activeTag?.equals(tagCount.tag, ignoreCase = true) == true
                        KindChip(
                            label = "#${tagCount.tag}",
                            count = tagCount.count,
                            selected = selected,
                            onClick = {
                                if (selected) {
                                    viewModel.clearTagFilter()
                                } else {
                                    viewModel.setTagFilter(tagCount.tag)
                                }
                            },
                        )
                    }
                }
            }

            // sort row + Select
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 16.dp),
            ) {
                Text(
                    text = AppSettings.sortLabel(sortOrder),
                    style = MaterialTheme.typography.labelLarge,
                    color = BrandColors.OnBackground,
                )
                Text(
                    text = " · ${activeCollectionName ?: "all hosts"}",
                    style = MaterialTheme.typography.labelLarge,
                    color = BrandColors.Faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ViewModeToggle(
                    layout = feedLayout,
                    onLayoutChange = viewModel::setFeedLayout,
                )
                Spacer(Modifier.width(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            if (selectionMode) exitSelection() else selectionMode = true
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (selectionMode) "Done" else "Select",
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.AccentSoft,
                    )
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // pull-to-refresh (parity #20): a real delta sync, and a
            // failure is named in the banner below — the cached grid
            // stays under it, never blanked.
            refreshError?.let { message ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 12.dp, top = 10.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(BrandColors.ErrorContainer.copy(alpha = 0.85f))
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::refreshManually) { Text("Retry") }
                    IconButton(
                        onClick = viewModel::dismissRefreshError,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Clear,
                            contentDescription = "Dismiss refresh error",
                            tint = BrandColors.Error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            androidx.compose.material3.pulltorefresh.PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = viewModel::refreshManually,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                when {
                    loading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))

                    error != null -> GalleryError(
                        message = error.orEmpty(),
                        onRetry = viewModel::refresh,
                        onOpenSettings = onOpenSettings,
                        modifier = Modifier.align(Alignment.Center),
                    )

                    items.isEmpty() -> GalleryEmpty(
                        onOpenSettings = onOpenSettings,
                        modifier = Modifier.align(Alignment.Center),
                    )

                    else -> PhotoFeed(
                        items = items,
                        provider = provider,
                        selectionMode = selectionMode,
                        selectedIds = selectedIds,
                        density = gridDensity,
                        onDensityChange = viewModel::setGridDensity,
                        layout = feedLayout,
                        sortOrder = sortOrder,
                        // prev/next walks THIS list — the active
                        // search/filter/sort/collection order (parity #33)
                        onOpenItem = { item ->
                            DetailNavList.set(items.map { it.id })
                            onOpenItem(item)
                        },
                        onToggleSelect = { item ->
                            selectedIds = if (item.id in selectedIds) {
                                selectedIds - item.id
                            } else {
                                selectedIds + item.id
                            }
                        },
                        onLongPress = { item ->
                            selectionMode = true
                            selectedIds = selectedIds + item.id
                        },
                        onOpenSettings = onOpenSettings,
                    )
                }
            }
        }

        // selection bar, floating above the bottom navigation
        if (selectionMode) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = BrandColors.Surface.copy(alpha = 0.97f),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)),
                shadowElevation = 12.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 96.dp),
            ) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                ) {
                    Text(
                        text = "${selectedIds.size} selected",
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.OnBackground,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val bulkBusy = trashing || bulkProgress != null
                        TextButton(
                            enabled = selectedIds.isNotEmpty() && !bulkBusy,
                            onClick = {
                                bulkTitle = "Downloading"
                                viewModel.bulkDownload(
                                    items.filter { it.id in selectedIds },
                                )
                            },
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Download")
                        }
                        TextButton(
                            enabled = selectedIds.isNotEmpty() && !bulkBusy,
                            onClick = {
                                val selected = items.filter { it.id in selectedIds }
                                bulkVaultHosts = com.imgvault.app.ui.vault
                                    .defaultVaultHosts(
                                        selected.maxOfOrNull { it.fileSize ?: 0L } ?: 0L,
                                    )
                                showVaultPicker = true
                            },
                        ) {
                            Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Vault")
                        }
                        TextButton(
                            enabled = selectedIds.isNotEmpty() && !bulkBusy,
                            onClick = { trashError = null; showTrashConfirm = true },
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Trash")
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { exitSelection() }) { Text("Done") }
                    }
                }
            }
        }
    }

    if (showVaultPicker) {
        val selected = items.filter { it.id in selectedIds }
        val largest = selected.maxOfOrNull { it.fileSize ?: 0L } ?: 0L
        val vaultSelectionError = com.imgvault.app.data.vault.vaultLegSelectionError(
            com.imgvault.app.data.vault.vaultLegPlans(
                bulkVaultHosts,
                largest,
                com.imgvault.app.ui.vault.configuredVaultHosts(),
            ),
        )
        AlertDialog(
            onDismissRequest = { showVaultPicker = false },
            title = { Text("Move ${selected.size} items to vault?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Media is encrypted and uploaded as vault blobs; " +
                            "link items vault as metadata only. Host " +
                            "eligibility is judged on the largest selected " +
                            "item, so a picked host can take every item.",
                    )
                    com.imgvault.app.ui.vault.VaultHostPicker(
                        selected = bulkVaultHosts,
                        plainBytes = largest,
                        onSelectedChange = { bulkVaultHosts = it },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selected.isNotEmpty() && vaultSelectionError == null,
                    onClick = {
                        showVaultPicker = false
                        bulkTitle = "Moving to vault"
                        viewModel.bulkMoveToVault(selected, bulkVaultHosts)
                    },
                ) { Text("Move to vault") }
            },
            dismissButton = {
                TextButton(onClick = { showVaultPicker = false }) { Text("Cancel") }
            },
        )
    }

    bulkProgress?.let { progress ->
        BulkProgressDialog(title = bulkTitle, progress = progress)
    }
    bulkSummary?.let { summary ->
        BulkSummaryDialog(
            title = bulkTitle,
            summary = summary,
            onDone = {
                viewModel.dismissBulkSummary()
                exitSelection()
            },
        )
    }

    createdShareLink?.let { link ->
        ShareLinkDialog(link = link, onDismiss = { createdShareLink = null })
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
                        Text(error, color = BrandColors.Error)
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
                                onQueuedItem(queued.id)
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

    if (showTrashConfirm) {
        AlertDialog(
            onDismissRequest = { if (!trashing) showTrashConfirm = false },
            title = { Text("Move ${selectedIds.size} items to trash?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("They stay in Trash until you delete them forever. Host copies are only removed on a permanent delete.")
                    trashError?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !trashing,
                    onClick = {
                        scope.launch {
                            trashing = true
                            trashError = null
                            val failures = mutableListOf<String>()
                            for (id in selectedIds) {
                                val moved = runCatchingCancellable {
                                    ServiceLocator.galleryRepository.moveToTrash(id)
                                }.getOrElse { error ->
                                    failures += error.message ?: id
                                    false
                                }
                                if (!moved && failures.isEmpty()) failures += id
                            }
                            trashing = false
                            viewModel.refresh()
                            if (failures.isEmpty()) {
                                showTrashConfirm = false
                                exitSelection()
                            } else {
                                trashError =
                                    "${failures.size} of ${selectedIds.size} could not be moved to trash."
                            }
                        }
                    },
                ) { Text("Move to trash") }
            },
            dismissButton = {
                TextButton(enabled = !trashing, onClick = { showTrashConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/** the round translucent header buttons of the mockup */
@Composable
private fun HeaderIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = Color.White.copy(alpha = 0.06f),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.09f)),
        modifier = Modifier.size(42.dp),
    ) {
        IconButton(onClick = onClick) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = BrandColors.OnBackground,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Collections / Trash / App update — the old top bar's remaining actions */
@Composable
private fun OverflowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onAddFiles: () -> Unit,
    onPasteUrl: () -> Unit,
    onOpenCollections: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenUpdate: () -> Unit,
    shareLabel: String = "Share All",
    shareBusy: Boolean = false,
    onShareView: () -> Unit = {},
    onOpenSharedLinks: () -> Unit = {},
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("Add files") },
            leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
            onClick = onAddFiles,
        )
        DropdownMenuItem(
            text = { Text("Paste URL") },
            leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null) },
            onClick = onPasteUrl,
        )
        DropdownMenuItem(
            text = { Text("Collections") },
            leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null) },
            onClick = onOpenCollections,
        )
        DropdownMenuItem(
            text = { Text(if (shareBusy) "Creating share link…" else shareLabel) },
            leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
            enabled = !shareBusy,
            onClick = onShareView,
        )
        DropdownMenuItem(
            text = { Text("Shared links") },
            leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null) },
            onClick = onOpenSharedLinks,
        )
        DropdownMenuItem(
            text = { Text("Trash") },
            leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
            onClick = onOpenTrash,
        )
        DropdownMenuItem(
            text = { Text("App update") },
            leadingIcon = { Icon(Icons.Filled.SystemUpdate, contentDescription = null) },
            onClick = onOpenUpdate,
        )
    }
}

/** one kind chip: label + muted count, the selected one a light pill */
@Composable
private fun KindChip(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = if (selected) BrandColors.ChipSelected else Color.White.copy(alpha = 0.055f),
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (selected) BrandColors.ChipSelected else Color.White.copy(alpha = 0.09f),
        ),
        modifier = Modifier
            .height(35.dp)
            .clickable { onClick() },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            modifier = Modifier.padding(horizontal = 11.dp),
        ) {
            Text(
                text = label,
                style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = if (selected) BrandColors.ChipSelectedText else BrandColors.Muted,
            )
            Text(
                text = count.toString(),
                style = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                color = if (selected) BrandColors.ChipSelectedCount else BrandColors.Faint,
            )
        }
    }
}

/** the kind chip labels — the extension's MEDIA_FILTER_OPTIONS, pluralised */
private val KIND_FILTER_LABELS = mapOf(
    GalleryFilter.MEDIA_FILTER_ALL to "All",
    "image" to "Images",
    "video" to "Videos",
    "audio" to "Audio",
    "link" to "Links",
    "scene" to "Scenes",
)

/**
 * The feed itself: date headers with the photo rows under them.
 *
 * The grid is the shared one — the vault draws the very same feed.
 */
@Composable
private fun PhotoFeed(
    items: List<MediaItem>,
    provider: String,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    density: Float,
    onDensityChange: (Float) -> Unit,
    layout: String = AppSettings.FEED_LAYOUT_GRID,
    sortOrder: String = AppSettings.SORT_NEWEST,
    onOpenItem: (MediaItem) -> Unit,
    onToggleSelect: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    // grid/list anchor (parity #19): toggling keeps the place —
    // the first visible item of one layout opens the other
    var anchorKey by remember { mutableStateOf<String?>(null) }
    val dayKeyOf: (MediaItem) -> String? = {
        isoDayOf(it.internalAddedTimestamp.ifEmpty { it.creationDate })
    }
    val showRail = sortOrder == AppSettings.SORT_NEWEST ||
        sortOrder == AppSettings.SORT_OLDEST
    if (layout == AppSettings.FEED_LAYOUT_LIST) {
        val initial = remember {
            entryIndexOfKey(buildListEntries(items, dayKeyOf), { it.id }, anchorKey)
        }
        ListFeed(
            items = items,
            dayKeyOf = dayKeyOf,
            keyOf = { it.id },
            bottomPaddingDp = 104f,
            initialEntryIndex = initial,
            onFirstVisibleKey = { anchorKey = it },
            showRail = showRail,
        ) { item ->
            GalleryListRow(
                item = item,
                provider = provider,
                selected = item.id in selectedIds,
                selectionMode = selectionMode,
                onOpen = {
                    if (selectionMode) onToggleSelect(item) else onOpenItem(item)
                },
                onLongPress = { onLongPress(item) },
                onOpenSettings = onOpenSettings,
            )
        }
        return
    }
    val initial = remember {
        entryIndexOfKey(
            buildGrid(
                items = items,
                ratioOf = { it.aspectRatio },
                dayKeyOf = dayKeyOf,
                containerWidthDp = 390f,
                targetRatio = AppSettings.gridColumnsFor(density).toFloat(),
            ),
            { it.id },
            anchorKey,
        )
    }
    JustifiedGrid(
        items = items,
        ratioOf = { it.aspectRatio },
        dayKeyOf = dayKeyOf,
        bottomPaddingDp = 104f,
        density = density,
        onDensityChange = onDensityChange,
        keyOf = { it.id },
        initialEntryIndex = initial,
        onFirstVisibleKey = { anchorKey = it },
        showRail = showRail,
    ) { item, widthDp, heightDp ->
        PhotoTile(
            item = item,
            provider = provider,
            widthDp = widthDp,
            heightDp = heightDp,
            selected = item.id in selectedIds,
            selectionMode = selectionMode,
            onOpen = {
                if (selectionMode) onToggleSelect(item) else onOpenItem(item)
            },
            onLongPress = { onLongPress(item) },
            onOpenSettings = onOpenSettings,
        )
    }
}

/** one list row (parity #19): the same tile as thumb + title/meta/tags */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun GalleryListRow(
    item: MediaItem,
    provider: String,
    selected: Boolean,
    selectionMode: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Color.White.copy(alpha = 0.045f),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (selected) BrandColors.Accent else Color.White.copy(alpha = 0.08f),
                RoundedCornerShape(16.dp),
            )
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(8.dp),
        ) {
            PhotoTile(
                item = item,
                provider = provider,
                widthDp = 112f,
                heightDp = 96f,
                selected = selected,
                selectionMode = selectionMode,
                onOpen = onOpen,
                onLongPress = onLongPress,
                onOpenSettings = onOpenSettings,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.title.ifBlank { item.fileName.ifBlank { "Untitled" } },
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = galleryListMeta(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.tags.isNotEmpty()) {
                    Text(
                        text = item.tags.take(3).joinToString("  ") { "#$it" },
                        style = MaterialTheme.typography.labelMedium,
                        color = BrandColors.AccentSoft,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun galleryListMeta(item: MediaItem): String {
    val bits = mutableListOf<String>()
    val day = isoDayOf(item.internalAddedTimestamp.ifEmpty { item.creationDate })
    if (day != null) bits += day
    bits += detailKindLabel(item)
    item.fileSize?.let { bits += formatDetailBytes(it) }
    if (item.durationLabel.isNotEmpty()) bits += item.durationLabel
    if (item.width != null && item.height != null) {
        bits += "${item.width}×${item.height}"
    }
    return bits.joinToString(" · ")
}

/** one photo tile at the item's original aspect, from the justified grid */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PhotoTile(
    item: MediaItem,
    provider: String,
    widthDp: Float,
    heightDp: Float,
    selected: Boolean,
    selectionMode: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    // The candidate chain + self-heal (1.0.61) lives in
    // rememberHealedImage — the SAME machinery the detail screen
    // draws (#34), not a tile-only copy. The tile adds only its
    // disk thumbnail and video-frame paths on top.
    val isLink = item.isLink
    // a frame fetched once lives on disk (filesDir/thumbs/<id>.jpg) — the
    // tile shows the file, instantly, instead of re-decoding a frame over
    // the network on every gallery entry (1.0.48). The fetch runs once per
    // video, in the background; until it lands the URL path below still
    // applies, so a tile is never worse off than before.
    val thumbStore = remember { ServiceLocator.videoThumbStore }
    var diskThumb by remember(item.id) { mutableStateOf(thumbStore.get(item.id)) }
    LaunchedEffect(item.id) {
        if (item.isVideo && diskThumb == null) {
            diskThumb = runCatchingCancellable { thumbStore.fetchAndStore(item, provider) }.getOrNull()
        }
    }
    var diskThumbFailed by remember(item.id) { mutableStateOf(false) }
    var linkFaviconFailed by remember(item.id) { mutableStateOf(false) }
    val showDiskThumbEarly = diskThumb != null && !diskThumbFailed
    val healed = rememberHealedImage(
        item = item,
        provider = provider,
        healGate = !showDiskThumbEarly,
    )
    val currentCandidate = healed.currentCandidate
    val exhausted = healed.exhausted
    val fsId = item.teraboxFsId
    val teraboxPath = item.teraboxPath
    // a video with no thumbnail URL at all: a real frame from the
    // video's direct URL is the thumbnail instead — the frame decoder
    // reads it without downloading the whole video.
    val videoUrl = if (item.isVideo) item.displayVideo(provider)?.url.orEmpty() else ""
    var freshVideo by remember(videoUrl, fsId) { mutableStateOf<String?>(null) }
    var triedFreshVideo by remember(videoUrl, fsId) { mutableStateOf(false) }
    var videoFrameFailed by remember(item.id) { mutableStateOf(false) }
    val effectiveVideo = freshVideo ?: videoUrl
    val showDiskThumb = showDiskThumbEarly
    val showCandidate = !showDiskThumb && currentCandidate != null
    val showVideoFrame = !showDiskThumb && exhausted && item.isVideo &&
        effectiveVideo.isNotEmpty() && !videoFrameFailed

    // the frame decoder needs a working video URL; a stored TeraBox
    // dlink is as stale as the thumbnail, so mint a fresh one when the
    // tile falls through to the decoder.
    LaunchedEffect(showVideoFrame) {
        if (showVideoFrame && videoUrl.isNotEmpty() && !triedFreshVideo &&
            (fsId.isNotEmpty() || teraboxPath.isNotEmpty())
        ) {
            triedFreshVideo = true
            val outcome = runCatchingCancellable {
                ServiceLocator.teraBoxClient.resolveDlinkDetailed(
                    fsId,
                    item.title,
                    knownPath = teraboxPath,
                )
            }.getOrNull()
            val fresh = (outcome as? TeraBoxMintOutcome.Success)?.url
            if (!fresh.isNullOrEmpty() && fresh != videoUrl) {
                Log.i("ImgVault", "terabox fresh dlink for $fsId")
                freshVideo = fresh
            } else {
                val failure = outcome as? TeraBoxMintOutcome.Failed
                Log.w(
                    "ImgVault",
                    "terabox dlink refresh failed for $fsId: " +
                        "${failure?.message} — decoding stored url",
                )
                if (failure != null) {
                    healed.refreshNote = failure.message
                    healed.refreshNeedsLogin = failure.needsLogin || failure.needsVerify
                }
            }
        }
    }

    val failureReason = healed.failureReason(videoFrameFailed)

    // A failed tile offers a retry in place — resetting the chain
    // re-tries every candidate and re-runs the heal, instead of
    // sitting broken until the app restarts. The actions render
    // INSIDE the fallback column, in flow under the reason: floating
    // Retry over the tile corner put the button on top of the reason
    // text and neither could be read (1.0.63 screenshot).
    val showTileActions = healed.showActions && !showDiskThumb && !showVideoFrame
    val tileActions: (@Composable () -> Unit)? = if (!showTileActions) {
        null
    } else {
        {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (healed.refreshNeedsLogin) {
                    Arrangement.SpaceBetween
                } else {
                    Arrangement.End
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (healed.refreshNeedsLogin) {
                    // dead session: the fix is signing in again, so
                    // the tile itself carries the tap target to
                    // Settings (TeraBox login lives there)
                    TextButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.height(32.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Text("Log in", fontSize = 12.sp, maxLines = 1)
                    }
                }
                TextButton(
                    onClick = {
                        healed.retry()
                        videoFrameFailed = false
                    },
                    modifier = Modifier.height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text("Retry", fontSize = 12.sp, maxLines = 1)
                }
            }
        }
    }
    // the fallback state: no picture on the tile, so no photo scrim
    // and no duration badge competing with the reason + actions
    val showFallback = !showDiskThumb && !showCandidate && !showVideoFrame

    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .height(heightDp.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress),
    ) {
        when {
            showDiskThumb -> SubcomposeAsyncImage(
                model = diskThumb,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = { TileFallback(item.title, isVideo = true, loading = true) },
                error = {
                    Log.w("ImgVault", "disk thumb failed: $diskThumb")
                    diskThumbFailed = true
                    TileFallback(item.title, isVideo = true, loading = true)
                },
            )

            showCandidate -> SubcomposeAsyncImage(
                model = currentCandidate,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = { TileFallback(item.title, isVideo = item.isVideo, loading = true) },
                error = {
                    healed.onCandidateFailed()
                    TileFallback(item.title, isVideo = item.isVideo, loading = true)
                },
            )

            showVideoFrame -> SubcomposeAsyncImage(
                model = ImageRequest.Builder(LocalContext.current)
                    .data(effectiveVideo)
                    .decoderFactory(VideoFrameDecoder.Factory())
                    .build(),
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = { TileFallback(item.title, isVideo = true, loading = true) },
                error = {
                    Log.w("ImgVault", "video frame failed: $effectiveVideo")
                    videoFrameFailed = true
                    VideoPlaceholder(reason = "Video frame failed to load")
                },
            )

            isLink -> LinkPlaceholder(title = item.title, reason = failureReason, actions = tileActions)

            item.isVideo -> VideoPlaceholder(reason = failureReason, actions = tileActions)

            else -> TileFallback(item.title, isVideo = false, reason = failureReason, actions = tileActions)
        }
        if (isLink) {
            if (item.faviconUrl.isNotEmpty() && !linkFaviconFailed) {
                SubcomposeAsyncImage(
                    model = item.faviconUrl,
                    contentDescription = null,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .size(20.dp),
                    error = { linkFaviconFailed = true },
                )
            }
            KindBadge(
                icon = Icons.Filled.Link,
                description = "Link",
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            )
        }
        // the mockup's bottom scrim, so badges stay readable on bright
        // photos — never over a fallback's reason text
        if (!showFallback) Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.62f to Color.Transparent,
                        1f to Color(0xFF0A0414).copy(alpha = 0.38f),
                    ),
                ),
        )
        if ((item.isVideo || item.isAudio) && !showFallback) {
            VideoBadge(
                duration = item.durationLabel,
                withPlayIcon = item.isVideo &&
                    (showDiskThumb || showCandidate || effectiveVideo.isNotEmpty()),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
            )
        }
        if (!item.isLink && item.isAudio) {
            KindBadge(
                icon = Icons.Filled.MusicNote,
                description = "Audio",
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            )
        }
        if (!item.isLink && item.isScene) {
            KindBadge(
                icon = Icons.Filled.ViewInAr,
                description = "3D scene",
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            )
        }
        if (selectionMode) {
            Icon(
                imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                contentDescription = if (selected) "Selected" else "Not selected",
                tint = if (selected) BrandColors.AccentSoft else Color.White.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .size(24.dp)
                    .background(Color(0xFF0C0518).copy(alpha = 0.45f), CircleShape),
            )
            if (selected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .border(2.dp, BrandColors.Accent, RoundedCornerShape(14.dp)),
                )
            }
        }
    }
}

/**
 * A link tile with no preview image: the honest Link icon + the title,
 * the way the web gallery renders a link with no og image (Link2
 * placeholder) — never a stretched 16px favicon. Same adaptive
 * fallback column as every other broken tile, actions in flow.
 */
@Composable
private fun LinkPlaceholder(
    title: String,
    reason: String? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    TileFallback(
        title = title,
        isVideo = false,
        reason = reason,
        icon = Icons.Filled.Link,
        actions = actions,
    )
}

@Composable
private fun GalleryError(
    message: String,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(modifier = modifier.padding(16.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "The gallery could not be loaded",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRetry) { Text("Retry") }
                OutlinedButton(onClick = onOpenSettings) { Text("Open Settings") }
            }
        }
    }
}

@Composable
private fun GalleryEmpty(
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "No items yet",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = "The Neon connection string is not set yet. Add it in Settings and the " +
                "gallery loads from your own database.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = onOpenSettings) { Text("Open Settings") }
    }
}
