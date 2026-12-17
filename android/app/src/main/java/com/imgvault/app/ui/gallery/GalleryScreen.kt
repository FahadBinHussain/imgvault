@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.gallery

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import coil.decode.VideoFrameDecoder
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.core.time.isoDayOf
import com.imgvault.app.data.link.LinkPreviewRefreshResult
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.ui.grid.JustifiedGrid
import com.imgvault.app.ui.grid.TileFallback
import com.imgvault.app.ui.grid.VideoBadge
import com.imgvault.app.ui.grid.VideoPlaceholder

/**
 * The gallery grid.
 *
 * The layout is Google Photos': the feed is packed into rows of photos that
 * all share one height, every photo keeps its own shape inside that height,
 * the photos have small rounded corners and the feed is grouped under a date
 * header. Nothing is squashed into a square.
 *
 * The drawing of that grid is SHARED with the vault (`ui/grid/JustifiedGrid`)
 * — the two feeds look and behave the same, and the geometry is pinned by one
 * set of unit tests.
 *
 * Every state says what is happening: a spinner while the feed loads, the
 * failure message with a retry when the database cannot be reached, and an
 * explicit "not configured yet" when the list is empty because there is no
 * Neon connection string. A silent empty grid would be indistinguishable from
 * "your library is empty".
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
    // Clearing the filter from the banner does NOT re-run this: the
    // key is the route's id, which does not change while this screen
    // is on top.
    LaunchedEffect(collectionId) {
        if (collectionId != null) {
            viewModel.setCollectionFilter(collectionId, collectionName ?: collectionId)
        }
    }

    // The feed lives in the local cache (1.0.48) — the grid shows the
    // cached rows the moment it composes, and a delete in the detail
    // screen or the trash would otherwise leave the item visible until a
    // relaunch (the same staleness 1.0.41 trap 3 found after uploads).
    // Sync on every resume after the first; the "first" is tracked in
    // the ViewModel, because a remembered flag here is re-created on every
    // return (Navigation Compose disposes this screen off the top). The
    // sync only applies the delta, so the grid never blanks on a return.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Keep the TeraBox session alive the way TeraBox itself does: the
    // jsToken is perishable (~12h) while the session cookie is durable
    // (days). When the gallery opens with a stale token, refresh it
    // silently in a headless WebView (the app's hidden tab — a real
    // browser, so TeraBox serves the logged-in page with a fresh token)
    // before the tiles try to mint fresh thumbnails. No paste, no login.
    // Runs at most once per gallery open, only when a cookie exists.
    // After a successful refresh the gallery reloads so the tiles
    // re-resolve thumbnails with the fresh token.
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        val refresher = ServiceLocator.teraBoxSessionRefresher
        val staleAfterMs = 11L * 60 * 60 * 1000
        if (refresher.isTokenStale(staleAfterMs)) {
            val ok = runCatching { refresher.refresh(context) }.getOrDefault(false)
            Log.i(
                "ImgVault",
                "terabox session auto-refresh on gallery open: ${if (ok) "fresh token" else "kept old token"}",
            )
            if (ok) viewModel.refresh()
        }
    }

    var sortMenuOpen by remember { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                // one line, never wrapped: with seven 48dp actions the
                // title slot shrank to ~36dp and "ImgVault" wrapped as
                // Img/Vau/.. (Dec 17 screenshot). Four actions stay
                // visible, the rest move to the overflow menu, and the
                // title itself refuses to wrap.
                title = { Text("ImgVault", maxLines = 1, softWrap = false) },
                actions = {
                    // the sort lives HERE now, not only in Settings: the
                    // extension's gallery has the same dropdown, and
                    // picking an order re-sorts the open grid and writes
                    // the same stored preference Settings reads.
                    Box {
                        IconButton(onClick = { sortMenuOpen = true }) {
                            Icon(Icons.Filled.Sort, contentDescription = "Sort order")
                        }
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
                    IconButton(onClick = onOpenQueue) {
                        Icon(Icons.Filled.CloudUpload, contentDescription = "Upload queue")
                    }
                    IconButton(onClick = onOpenVault) {
                        Icon(Icons.Filled.Lock, contentDescription = "Vault")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                    Box {
                        IconButton(onClick = { overflowOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More actions")
                        }
                        DropdownMenu(
                            expanded = overflowOpen,
                            onDismissRequest = { overflowOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("App update") },
                                leadingIcon = {
                                    Icon(Icons.Filled.SystemUpdate, contentDescription = null)
                                },
                                onClick = {
                                    overflowOpen = false
                                    onOpenUpdate()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Trash") },
                                leadingIcon = {
                                    Icon(Icons.Filled.Delete, contentDescription = null)
                                },
                                onClick = {
                                    overflowOpen = false
                                    onOpenTrash()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Collections") },
                                leadingIcon = {
                                    Icon(Icons.Filled.Folder, contentDescription = null)
                                },
                                onClick = {
                                    overflowOpen = false
                                    onOpenCollections()
                                },
                            )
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
            OutlinedTextField(
                value = query,
                onValueChange = viewModel::setQuery,
                label = { Text("Search") },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setQuery("") }) {
                            Icon(Icons.Filled.Clear, contentDescription = "Clear the search")
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )

            // the collection scope, when one is active: the name the
            // route carried, and the way back to all items. Back also
            // works — this banner is the in-place way out.
            if (activeCollectionId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Filled.Folder, contentDescription = null)
                    Text(
                        text = "Viewing collection: ${activeCollectionName ?: activeCollectionId}",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = viewModel::clearCollectionFilter) {
                        Text("Show all")
                    }
                }
            }

            Text(
                text = "${items.size} items · ${AppSettings.sortLabel(sortOrder)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )

            // the kind filter, with per-kind counts over the searched
            // set — a chip shows how many items it would show, like
            // the extension's gallery filter row.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GalleryFilter.MEDIA_FILTERS.forEach { kind ->
                    FilterChip(
                        selected = mediaFilter == kind,
                        onClick = { viewModel.setMediaFilter(kind) },
                        label = {
                            Text("${KIND_FILTER_LABELS[kind]} (${kindCounts[kind] ?: 0})")
                        },
                    )
                }
            }

            Box(modifier = Modifier
                .fillMaxWidth()
                .weight(1f)) {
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
                        onOpenItem = onOpenItem,
                    )
                }
            }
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
    onOpenItem: (MediaItem) -> Unit,
) {
    JustifiedGrid(
        items = items,
        ratioOf = { it.aspectRatio },
        dayKeyOf = { isoDayOf(it.internalAddedTimestamp.ifEmpty { it.creationDate }) },
    ) { item, widthDp, heightDp ->
        PhotoTile(
            item = item,
            provider = provider,
            widthDp = widthDp,
            heightDp = heightDp,
            onOpen = { onOpenItem(item) },
        )
    }
}

/** one photo, cropped to fill its own shape — never squashed */
@Composable
private fun PhotoTile(
    item: MediaItem,
    provider: String,
    widthDp: Float,
    heightDp: Float,
    onOpen: () -> Unit,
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
            diskThumb = runCatching { thumbStore.fetchAndStore(item, provider) }.getOrNull()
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
    var refreshNote by remember(item.id, baseCandidates) { mutableStateOf<String?>(null) }
    var linkFaviconFailed by remember(item.id) { mutableStateOf(false) }
    val candidates = (baseCandidates + freshCandidates).distinct()
    val currentCandidate = candidates.getOrNull(candidateIndex)
    val exhausted = currentCandidate == null
    val fsId = item.teraboxFsId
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
    LaunchedEffect(exhausted, triedFresh) {
        if (!exhausted || triedFresh || showDiskThumb) return@LaunchedEffect
        if (isLink) {
            triedFresh = true
            refreshNote = "Refreshing preview…"
            val result = runCatching {
                ServiceLocator.linkPreviewRefresher.refresh(item, baseCandidates.firstOrNull().orEmpty())
            }.onFailure {
                Log.w("ImgVault", "link preview refresh failed for ${item.id}: ${it.message}")
            }.getOrNull()
            when (result) {
                is LinkPreviewRefreshResult.Updated -> {
                    Log.i("ImgVault", "link preview healed for ${item.id}")
                    refreshNote = null
                    freshCandidates = freshCandidates + result.url
                    candidateIndex = candidates.size
                }
                is LinkPreviewRefreshResult.Gated ->
                    refreshNote = "No preview image found on the page"
                is LinkPreviewRefreshResult.AlreadyGated ->
                    refreshNote = "No preview image found on the page"
                is LinkPreviewRefreshResult.AlreadyClaimed ->
                    refreshNote = "Preview failed to load"
                null -> refreshNote = "Preview refresh failed"
            }
        } else if (fsId.isNotEmpty()) {
            triedFresh = true
            val freshThumb = runCatching {
                ServiceLocator.teraBoxClient.resolveThumbnail(fsId)
            }.getOrNull()
            val freshDirect = if (item.isVideo) {
                null
            } else {
                runCatching {
                    ServiceLocator.teraBoxClient.resolveDlink(fsId, item.title)
                }.getOrNull()
            }
            val minted = listOfNotNull(freshThumb, freshDirect)
                .filter { it.isNotEmpty() && it !in candidates }
            if (minted.isNotEmpty()) {
                Log.i("ImgVault", "terabox fresh image url for $fsId")
                freshCandidates = freshCandidates + minted
                candidateIndex = candidates.size
            } else {
                Log.w("ImgVault", "terabox image refresh failed for $fsId")
                refreshNote = "TeraBox refresh failed"
            }
        }
    }
    // the frame decoder needs a working video URL; a stored TeraBox
    // dlink is as stale as the thumbnail, so mint a fresh one when the
    // tile falls through to the decoder.
    LaunchedEffect(showVideoFrame) {
        if (showVideoFrame && videoUrl.isNotEmpty() && !triedFreshVideo && fsId.isNotEmpty()) {
            triedFreshVideo = true
            val fresh = runCatching { ServiceLocator.teraBoxClient.resolveDlink(fsId, item.title) }.getOrNull()
            if (!fresh.isNullOrEmpty() && fresh != videoUrl) {
                Log.i("ImgVault", "terabox fresh dlink for $fsId")
                freshVideo = fresh
            } else {
                Log.w("ImgVault", "terabox dlink refresh failed for $fsId — decoding stored url")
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

    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .height(heightDp.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onOpen() },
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

            isLink -> LinkPlaceholder(title = item.title, reason = failureReason)

            item.isVideo -> VideoPlaceholder(reason = failureReason)

            else -> TileFallback(item.title, isVideo = false, reason = failureReason)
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
            LinkBadge(modifier = Modifier.align(Alignment.BottomStart).padding(6.dp))
        }
        if (item.isVideo) {
            VideoBadge(
                duration = item.durationLabel,
                withPlayIcon = showDiskThumb || showCandidate || effectiveVideo.isNotEmpty(),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
            )
        }
        // a failed tile offers a retry in place — resetting the chain
        // re-tries every candidate and re-runs the heal, instead of
        // sitting broken until the app restarts.
        if (exhausted && !showDiskThumb && !showVideoFrame &&
            (candidates.isNotEmpty() || isLink || fsId.isNotEmpty())
        ) {
            TextButton(
                onClick = {
                    candidateIndex = 0
                    freshCandidates = emptyList()
                    triedFresh = false
                    refreshNote = null
                    videoFrameFailed = false
                },
                modifier = Modifier.align(Alignment.BottomEnd),
            ) {
                Text("Retry")
            }
        }
    }
}

/**
 * A link tile with no preview image: the honest Link icon + the title,
 * the way the web gallery renders a link with no og image (Link2
 * placeholder) — never a stretched 16px favicon.
 */
@Composable
private fun LinkPlaceholder(title: String, reason: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(8.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Filled.Link,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (!reason.isNullOrEmpty()) {
            Text(
                text = reason,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/** the link mark on a link tile, mirroring the video badge */
@Composable
private fun LinkBadge(modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.scrim,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier,
    ) {
        Icon(
            imageVector = Icons.Filled.Link,
            contentDescription = "Link",
            modifier = Modifier
                .padding(4.dp)
                .size(16.dp),
        )
    }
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
