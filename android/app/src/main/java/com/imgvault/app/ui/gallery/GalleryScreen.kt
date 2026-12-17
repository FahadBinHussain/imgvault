@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.gallery

import android.util.Log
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.imgvault.app.core.terabox.pickMintFailure
import com.imgvault.app.core.terabox.teraBoxMintCrashFailure
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.core.time.isoDayOf
import com.imgvault.app.data.link.LinkPreviewRefreshResult
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.LinkMediaExtractor
import com.imgvault.app.ui.grid.JustifiedGrid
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
    onOpenItem: (MediaItem) -> Unit,
    collectionId: String? = null,
    collectionName: String? = null,
    modifier: Modifier = Modifier,
    viewModel: GalleryViewModel = viewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val totalCount by viewModel.totalCount.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val provider by viewModel.provider.collectAsStateWithLifecycle()
    val sortOrder by viewModel.sortOrder.collectAsStateWithLifecycle()
    val mediaFilter by viewModel.mediaFilter.collectAsStateWithLifecycle()
    val kindCounts by viewModel.kindCounts.collectAsStateWithLifecycle()
    val activeCollectionId by viewModel.collectionId.collectAsStateWithLifecycle()
    val activeCollectionName by viewModel.collectionName.collectAsStateWithLifecycle()

    // A collection opens the gallery already scoped to it — the route
    // carries the id and the name, and the ViewModel holds the scope
    // (not a screen-local remember: Navigation Compose disposes this
    // screen off the top, and the scope must survive the back stack).
    LaunchedEffect(collectionId) {
        if (collectionId != null) {
            viewModel.setCollectionFilter(collectionId, collectionName ?: collectionId)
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
    val scope = rememberCoroutineScope()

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
                        colors = listOf(Color(0xFF6D28D9).copy(alpha = 0.34f), Color.Transparent),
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
                        onOpenCollections = { overflowOpen = false; onOpenCollections() },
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
                    color = Color(0xFFE9DEFC),
                )
                Text(
                    text = " · ${activeCollectionName ?: "all hosts"}",
                    style = MaterialTheme.typography.labelLarge,
                    color = BrandColors.Faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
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

            Box(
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
                        onOpenItem = onOpenItem,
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                ) {
                    Text(
                        text = "${selectedIds.size} selected",
                        style = MaterialTheme.typography.labelLarge,
                        color = BrandColors.OnBackground,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = selectedIds.isNotEmpty() && !trashing,
                        onClick = { trashError = null; showTrashConfirm = true },
                    ) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Trash")
                    }
                    TextButton(onClick = { exitSelection() }) { Text("Done") }
                }
            }
        }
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
                tint = Color(0xFFE9DEFC),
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
    onOpenCollections: () -> Unit,
    onOpenTrash: () -> Unit,
    onOpenUpdate: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("Collections") },
            leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null) },
            onClick = onOpenCollections,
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
                color = if (selected) BrandColors.ChipSelectedText else Color(0xFFD9CDF2),
            )
            Text(
                text = count.toString(),
                style = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold),
                color = if (selected) BrandColors.ChipSelectedCount else Color(0xFF9D86C9),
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
    onOpenItem: (MediaItem) -> Unit,
    onToggleSelect: (MediaItem) -> Unit,
    onLongPress: (MediaItem) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    JustifiedGrid(
        items = items,
        ratioOf = { it.aspectRatio },
        dayKeyOf = { isoDayOf(it.internalAddedTimestamp.ifEmpty { it.creationDate }) },
        bottomPaddingDp = 104f,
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
    // The candidate chain (1.0.61): the tile used to try exactly ONE
    // url, so one dead thumbnail — or an item whose only copy sits on a
    // host the old lookup never checked, or only as a source image —
    // rendered as a mute broken-image placeholder forever. Now the
    // tile walks every candidate the web gallery would try
    // (MediaItem.tileImageCandidates / linkPreviewCandidates), each
    // failure logged, and only when every candidate has failed does it
    // say so, with the reason and a retry.
    val isLink = item.isLink
    val baseCandidates = remember(item, provider) {
        if (isLink) item.linkPreviewCandidates(provider) else item.tileImageCandidates(provider)
    }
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
    // fresh urls minted after the stored ones failed: a TeraBox
    // thumbnail/dlink (8h expiry — for images too, not only videos;
    // the old refresh was gated on isVideo, so an expired TeraBox
    // image thumbnail never healed) or a re-scraped link preview.
    var freshCandidates by remember(item.id) { mutableStateOf<List<String>>(emptyList()) }
    var candidateIndex by remember(item.id, baseCandidates) { mutableStateOf(0) }
    var diskThumbFailed by remember(item.id) { mutableStateOf(false) }
    var triedFresh by remember(item.id, baseCandidates) { mutableStateOf(false) }
    // Retry bumps this to re-run the heal effect. triedFresh itself
    // must NEVER be a LaunchedEffect key: the effect sets it true as
    // its first step, which cancelled the effect's own coroutine —
    // and runCatching swallowed that cancellation into the tile as
    // "TeraBox refresh crashed: The composition…" (1.0.63).
    var healAttempt by remember(item.id, baseCandidates) { mutableIntStateOf(0) }
    var refreshNote by remember(item.id, baseCandidates) { mutableStateOf<String?>(null) }
    var refreshNeedsLogin by remember(item.id, baseCandidates) { mutableStateOf(false) }
    val tileContext = LocalContext.current
    var linkFaviconFailed by remember(item.id) { mutableStateOf(false) }
    val candidates = (baseCandidates + freshCandidates).distinct()
    val currentCandidate = candidates.getOrNull(candidateIndex)
    val exhausted = currentCandidate == null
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
    val showDiskThumb = diskThumb != null && !diskThumbFailed
    val showCandidate = !showDiskThumb && currentCandidate != null
    val showVideoFrame = !showDiskThumb && exhausted && item.isVideo &&
        effectiveVideo.isNotEmpty() && !videoFrameFailed

    // every stored candidate failed (or there never was one): heal.
    // A link re-scrapes its page for a fresh preview — including when
    // NO preview was ever stored, which the old failure-only trigger
    // never healed. Anything on TeraBox mints a fresh thumbnail (and,
    // for a still image, a fresh direct link). The refresher's own
    // claim + 7-day gate keep this to one scrape per item per session.
    LaunchedEffect(exhausted, healAttempt, showDiskThumb) {
        if (!exhausted || triedFresh || showDiskThumb) return@LaunchedEffect
        if (isLink) {
            triedFresh = true
            refreshNote = "Refreshing preview…"
            // Plain fetch first, rendered page as the labelled second
            // method (1.0.65): a plain fetch sees a JS/login shell on
            // sites like Facebook, so the old heal-only-plain chain
            // gated those links as "no preview" forever. Manual
            // Retry (healAttempt > 0) forces past the session claim
            // and the 7-day gate — it really re-runs the chain.
            val result = runCatchingCancellable {
                ServiceLocator.linkPreviewRefresher.refresh(
                    item,
                    baseCandidates.firstOrNull().orEmpty(),
                    force = healAttempt > 0,
                    renderedScrape = { pageUrl ->
                        LinkMediaExtractor(tileContext, ServiceLocator.http)
                            .scrapeRenderedPreview(pageUrl)
                    },
                )
            }.onFailure {
                Log.w("ImgVault", "link preview refresh failed for ${item.id}: ${it.message}")
            }.getOrNull()
            when (result) {
                is LinkPreviewRefreshResult.Updated -> {
                    Log.i(
                        "ImgVault",
                        "link preview healed for ${item.id} via ${result.method}",
                    )
                    refreshNote = null
                    freshCandidates = freshCandidates + result.url
                    candidateIndex = candidates.size
                }
                is LinkPreviewRefreshResult.Gated -> refreshNote = result.reason
                is LinkPreviewRefreshResult.Failed -> refreshNote = result.reason
                is LinkPreviewRefreshResult.AlreadyGated ->
                    refreshNote =
                        "No preview image found last check — tap Retry to re-scrape now"
                is LinkPreviewRefreshResult.AlreadyClaimed ->
                    refreshNote = "Preview re-scrape already ran this session — tap Retry"
                null -> refreshNote = "Preview refresh crashed — tap Retry"
            }
        } else if (fsId.isNotEmpty() || teraboxPath.isNotEmpty()) {
            triedFresh = true
            // Mint with the REAL failure reason attached (1.0.63). The
            // old null-or-url mint collapsed a dead session, TeraBox's
            // security-verification gate (errno 4000023, stale jsToken)
            // and a gone file into one generic "TeraBox refresh
            // failed". A verify/login failure first runs the headless
            // WebView page-context refresh — the same one the upload
            // path runs — and retries the mint once: the session
            // cookie (ndus) is durable for days, only the jsToken
            // (~12h) is perishable, so this self-heals with no new
            // cookie and no login as long as the session is alive.
            // Tiles minting before the gallery-open refresh lands are
            // healed by this same retry instead of dying on the race.
            suspend fun mintOnce(): List<TeraBoxMintOutcome> {
                // Known path first — the exact filemetas-by-path mint
                // the working upload path makes. The heal used to
                // ignore the stored teraboxPath and depend on the
                // root listing containing the fs_id, so this tile
                // broke while uploads kept working (1.0.63).
                if (teraboxPath.isNotEmpty()) {
                    val byPath = ServiceLocator.teraBoxClient
                        .mintByPathDetailed(teraboxPath)
                    val pathFailure = byPath
                        .filterIsInstance<TeraBoxMintOutcome.Failed>()
                        .firstOrNull()
                    val pathMinted = byPath.any {
                        it is TeraBoxMintOutcome.Success
                    }
                    // stored path gone (renamed/moved on TeraBox):
                    // labelled second method — root-listing fs_id
                    // lookup, the fs_id being the stable id
                    if (!pathMinted && pathFailure?.errno == -9 &&
                        fsId.isNotEmpty()
                    ) {
                        Log.w(
                            "ImgVault",
                            "terabox tile heal: path $teraboxPath gone " +
                                "(errno -9) — second method: fs_id lookup",
                        )
                    } else {
                        if (item.isVideo) return listOf(byPath.first())
                        return byPath
                    }
                }
                val thumb = ServiceLocator.teraBoxClient
                    .resolveThumbnailDetailed(fsId)
                if (item.isVideo) return listOf(thumb)
                val direct = ServiceLocator.teraBoxClient
                    .resolveDlinkDetailed(fsId, item.title)
                return listOf(thumb, direct)
            }
            var outcomes = runCatchingCancellable { mintOnce() }.getOrElse {
                Log.w("ImgVault", "terabox tile heal mint threw", it)
                listOf(teraBoxMintCrashFailure(it))
            }
            val firstFailure = pickMintFailure(
                outcomes.filterIsInstance<TeraBoxMintOutcome.Failed>(),
            )
            val anyMinted = outcomes.any { it is TeraBoxMintOutcome.Success }
            if (!anyMinted && firstFailure != null &&
                (firstFailure.needsVerify || firstFailure.needsLogin)
            ) {
                Log.i(
                    "ImgVault",
                    "terabox tile heal: ${firstFailure.message} — " +
                        "refreshing page context and retrying once",
                )
                refreshNote = "Refreshing TeraBox session…"
                val refreshed = runCatchingCancellable {
                    ServiceLocator.teraBoxSessionRefresher.refresh(tileContext)
                }.getOrDefault(false)
                if (refreshed) {
                    outcomes = runCatchingCancellable { mintOnce() }.getOrElse {
                        Log.w("ImgVault", "terabox tile heal mint threw after refresh", it)
                        listOf(teraBoxMintCrashFailure(it))
                    }
                }
            }
            val minted = outcomes
                .filterIsInstance<TeraBoxMintOutcome.Success>()
                .map { it.url }
                .filter { it.isNotEmpty() && it !in candidates }
            if (minted.isNotEmpty()) {
                Log.i("ImgVault", "terabox fresh image url for $fsId")
                refreshNote = null
                refreshNeedsLogin = false
                freshCandidates = freshCandidates + minted
                candidateIndex = candidates.size
            } else {
                val failure = pickMintFailure(
                    outcomes.filterIsInstance<TeraBoxMintOutcome.Failed>(),
                )
                Log.w(
                    "ImgVault",
                    "terabox image refresh failed for $fsId: ${failure?.message}",
                )
                refreshNote = failure?.message
                    ?: "TeraBox returned no fresh image url — tap Retry"
                refreshNeedsLogin = failure?.needsLogin == true ||
                    failure?.needsVerify == true
            }
        }
    }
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
                    refreshNote = failure.message
                    refreshNeedsLogin = failure.needsLogin || failure.needsVerify
                }
            }
        }
    }

    val failureReason = when {
        refreshNote != null -> refreshNote
        isLink && baseCandidates.isEmpty() -> "No preview image saved for this link"
        isLink -> "Preview failed to load"
        item.isVideo && videoFrameFailed -> "Video frame failed to load"
        item.isVideo -> "No thumbnail for this video"
        baseCandidates.isEmpty() -> "No image link saved for this item"
        else -> "Image failed to load from every host"
    }

    // A failed tile offers a retry in place — resetting the chain
    // re-tries every candidate and re-runs the heal, instead of
    // sitting broken until the app restarts. The actions render
    // INSIDE the fallback column, in flow under the reason: floating
    // Retry over the tile corner put the button on top of the reason
    // text and neither could be read (1.0.63 screenshot).
    val showTileActions = exhausted && !showDiskThumb && !showVideoFrame &&
        (candidates.isNotEmpty() || isLink || fsId.isNotEmpty() ||
            teraboxPath.isNotEmpty())
    val tileActions: (@Composable () -> Unit)? = if (!showTileActions) {
        null
    } else {
        {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (refreshNeedsLogin) {
                    Arrangement.SpaceBetween
                } else {
                    Arrangement.End
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (refreshNeedsLogin) {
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
                        candidateIndex = 0
                        freshCandidates = emptyList()
                        triedFresh = false
                        refreshNote = null
                        refreshNeedsLogin = false
                        videoFrameFailed = false
                        healAttempt++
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
                    Log.w(
                        "ImgVault",
                        "tile image failed (${candidateIndex + 1}/${candidates.size}): $currentCandidate",
                    )
                    candidateIndex += 1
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
        if (item.isVideo && !showFallback) {
            VideoBadge(
                duration = item.durationLabel,
                withPlayIcon = showDiskThumb || showCandidate || effectiveVideo.isNotEmpty(),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
            )
        }
        if (!item.isLink && item.fileType.startsWith("audio/")) {
            KindBadge(
                icon = Icons.Filled.MusicNote,
                description = "Audio",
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
