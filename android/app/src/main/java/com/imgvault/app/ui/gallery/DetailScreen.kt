@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.gallery

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.DetailEdits
import com.imgvault.app.data.collections.Collection
import com.imgvault.app.data.withEdits
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.detailMediaAspectRatio
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.share.CreatedShareLink
import com.imgvault.app.data.upload.MissingHostRetryRunner
import com.imgvault.app.data.upload.destinationForHostKey
import com.imgvault.app.data.upload.missingHostRetryConfigFromSettings
import com.imgvault.app.ui.common.BrandCard
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CardDivider
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.HostTile
import com.imgvault.app.ui.common.PlayerChromeState
import com.imgvault.app.ui.common.PlayerSeekRow
import com.imgvault.app.ui.common.PlayerTransport
import com.imgvault.app.ui.common.rememberPlayerChromeState
import com.imgvault.app.ui.common.PushedPageHeader
import com.imgvault.app.ui.common.SectionLabel
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.ui.common.StatusOk
import com.imgvault.app.ui.share.ShareLinkDialog
import com.imgvault.app.ui.share.shareItemFile
import com.imgvault.app.ui.share.shareText
import com.imgvault.app.ui.theme.BrandColors
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** what the detail screen managed to load */
private sealed interface DetailLoadState {
    data object Loading : DetailLoadState

    /** the row is gone — deleted, or never existed under this id */
    data object Missing : DetailLoadState

    data class Ready(val item: MediaItem) : DetailLoadState

    data class Failed(val message: String) : DetailLoadState
}

/** the two host preferences the gallery and the player use */
private data class HostDefaults(val image: String, val video: String)

/** what the download-to-device button is doing right now */
private sealed interface DownloadState {
    data object Idle : DownloadState
    data class Downloading(val bytesRead: Long, val totalBytes: Long) : DownloadState
    data class Done(val fileName: String) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/** one host's playback failure — the picker names it, the user picks another */
private data class VideoFailure(val sourceKey: String, val label: String, val message: String)

/**
 * The full-screen item view.
 *
 * The zoom runs on the already decoded picture — the file is never re-encoded
 * and never re-uploaded, the app only paints the bitmap larger. The badge
 * names the host that actually answered, so a picture served by Pixvid while
 * ImgBB was preferred is never silently passed off as an ImgBB picture.
 */
@Composable
fun DetailScreen(
    itemId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** a tag chip tap opens the gallery scoped to that exact tag (parity #22) */
    onOpenTag: (String) -> Unit = {},
) {
    var reloadKey by remember { mutableIntStateOf(0) }
    // prev/next (parity #33) walks the list the grid handed over;
    // the route id is only where the walk starts
    var currentId by remember(itemId) { mutableStateOf(itemId) }
    var showEdit by remember { mutableStateOf(false) }
    var editError by remember { mutableStateOf<String?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var showMoveToVault by remember { mutableStateOf(false) }
    var moveError by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf(false) }
    var moveVaultHosts by remember {
        mutableStateOf(com.imgvault.app.ui.vault.defaultVaultHosts(0))
    }
    var moveWarning by remember { mutableStateOf<String?>(null) }
    var showAssign by remember { mutableStateOf(false) }
    var assignError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var downloadState by remember { mutableStateOf<DownloadState>(DownloadState.Idle) }
    // parity #14: one missing-host retry at a time, progress + result
    // named per host; success swaps the Ready item so the row flips
    // Missing -> Stored in place
    var retryHostKey by remember { mutableStateOf<String?>(null) }
    var retryNote by remember { mutableStateOf<String?>(null) }
    var retryFailed by remember { mutableStateOf(false) }
    // parity #36/#44: public share link + share-out state
    var shareBusy by remember { mutableStateOf(false) }
    var shareNote by remember { mutableStateOf<String?>(null) }
    var shareFailed by remember { mutableStateOf(false) }
    var createdShareLink by remember { mutableStateOf<CreatedShareLink?>(null) }
    val detailContext = LocalContext.current

    // Download-to-device: the original file from the currently-playing /
    // shown source, into Downloads/ImgVault. One download at a time — a
    // second tap while one runs is ignored, not queued silently.
    fun startDownload(item: MediaItem, url: String, sourceKey: String) {
        if (downloadState is DownloadState.Downloading) return
        scope.launch {
            downloadState = DownloadState.Downloading(0L, -1L)
            try {
                val name = ServiceLocator.itemDownloader.download(item, url, sourceKey) { read, total ->
                    downloadState = DownloadState.Downloading(read, total)
                }
                downloadState = DownloadState.Done(name)
            } catch (e: Exception) {
                downloadState = DownloadState.Failed(
                    e.message ?: "Download failed for an unknown reason.",
                )
            }
        }
    }

    fun createShareLink(item: MediaItem, album: Boolean) {
        if (shareBusy) return
        shareBusy = true
        shareFailed = false
        shareNote = if (album) "Creating album share link…" else "Creating share link…"
        scope.launch {
            try {
                createdShareLink = if (album) {
                    val collectionId = item.collectionId.orEmpty()
                    ServiceLocator.shareLinksRepository.createCollectionLink(collectionId)
                } else {
                    ServiceLocator.shareLinksRepository.createItemLink(item.id)
                }
                shareNote = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                shareFailed = true
                shareNote = "Share link failed: " + (e.message ?: e::class.java.simpleName)
            } finally {
                shareBusy = false
            }
        }
    }

    fun shareFile(item: MediaItem) {
        if (shareBusy) return
        shareBusy = true
        shareFailed = false
        shareNote = "Preparing file to share…"
        scope.launch {
            try {
                val settings = ServiceLocator.settings.current()
                shareItemFile(
                    detailContext,
                    item,
                    settings.defaultGallerySource,
                    settings.defaultVideoSource,
                )
                shareNote = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                shareFailed = true
                shareNote = "Share failed: " + (e.message ?: e::class.java.simpleName)
            } finally {
                shareBusy = false
            }
        }
    }

    var state by remember { mutableStateOf<DetailLoadState>(DetailLoadState.Loading) }

    fun startHostRetry(item: MediaItem, hostKey: String) {
        if (retryHostKey != null) return
        val destination = destinationForHostKey(hostKey) ?: return
        val context = ServiceLocator.appContextForWork()
        retryHostKey = hostKey
        retryFailed = false
        retryNote = "Retrying ${hostLabel(hostKey)}…"
        scope.launch {
            try {
                val updated = MissingHostRetryRunner.retry(
                    context, item, destination,
                ) { step -> retryNote = step }
                if (currentId == item.id) {
                    state = DetailLoadState.Ready(updated)
                }
                retryNote = "Stored on ${hostLabel(hostKey)}"
                retryFailed = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                retryNote = e.message
                    ?: "The ${hostLabel(hostKey)} retry failed for an unknown reason."
                retryFailed = true
            } finally {
                retryHostKey = null
            }
        }
    }

        LaunchedEffect(currentId, reloadKey) {
        state = DetailLoadState.Loading
        state = try {
            val item = ServiceLocator.galleryRepository.loadItem(currentId)
            if (item == null) DetailLoadState.Missing else DetailLoadState.Ready(item)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            DetailLoadState.Failed(
                error.message ?: "The item could not be loaded: ${error::class.java.simpleName}",
            )
        }
    }

    // field editing (parity #32): optimistic apply so the screen
    // shows the edit at once, the write runs behind it, a failure
    // reverts to the pre-edit item and names itself — never a
    // silent half-save
    fun saveEdits(edits: DetailEdits) {
        val before = (state as? DetailLoadState.Ready)?.item ?: return
        showEdit = false
        editError = null
        state = DetailLoadState.Ready(before.withEdits(edits))
        scope.launch {
            try {
                val saved = ServiceLocator.galleryRepository
                    .updateItemFields(before.id, edits)
                // only land the result if the user is still on this item
                if (currentId == before.id) state = DetailLoadState.Ready(saved)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (currentId == before.id) state = DetailLoadState.Ready(before)
                editError = "Edit did not save: " +
                    (error.message ?: error::class.java.simpleName)
            }
        }
    }

    fun navigateTo(id: String) {
        downloadState = DownloadState.Idle
        shareNote = null
        shareFailed = false
        createdShareLink = null
        retryNote = null
        retryFailed = false
        editError = null
        currentId = id
    }

    val hosts by produceState(
        HostDefaults(AppSettings.DEFAULT_GALLERY_SOURCE, AppSettings.DEFAULT_VIDEO_SOURCE),
    ) {
        value = runCatching {
            val stored = ServiceLocator.settings.settings.first()
            HostDefaults(stored.defaultGallerySource, stored.defaultVideoSource)
        }.getOrDefault(
            HostDefaults(AppSettings.DEFAULT_GALLERY_SOURCE, AppSettings.DEFAULT_VIDEO_SOURCE),
        )
    }

    // The collections for the assign dialog — a failed load is an empty
    // list, not a broken detail screen: the dialog then offers only
    // "No collection" and the save fails loudly with the real reason.
    val collections by produceState<List<Collection>>(emptyList(), reloadKey) {
        value = runCatching {
            ServiceLocator.collectionsRepository.listCollections()
        }.getOrDefault(emptyList())
    }

    val readyItem = (state as? DetailLoadState.Ready)?.item
    var overflowOpen by remember { mutableStateOf(false) }
    // 3D viewer overlay (parity #2) — per item, so prev/next to
    // another item never inherits an open viewer
    var showSceneViewer by remember(currentId) { mutableStateOf(false) }
    // Google Photos detail chrome: tap the media to hide/show the
    // overlay bars; a fresh item always starts with them visible
    var chromeVisible by remember(currentId) { mutableStateOf(true) }
    val playerChrome = rememberPlayerChromeState(currentId)
    val detailScroll = remember(currentId) { ScrollState(0) }

    BrandPageBackground(modifier = modifier) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Google Photos chrome (decompiled photo_pager_fragment):
            // transparent toolbar over a 96dp top gradient scrim,
            // shown/hidden by tapping the media
            AnimatedVisibility(
                visible = chromeVisible || readyItem == null,
                enter = fadeIn() + slideInVertically { -it / 2 },
                exit = fadeOut() + slideOutVertically { -it / 2 },
                modifier = Modifier.align(Alignment.TopCenter).zIndex(2f),
            ) {
                Box {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(96.dp)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent),
                                ),
                            ),
                    )
                    PushedPageHeader(
                title = readyItem?.let { detailKindLabel(it) } ?: "Item",
                subtitle = readyItem?.let {
                    formatAddedLine(it.internalAddedTimestamp.ifEmpty { it.createdAt })
                }.orEmpty(),
                onBack = onBack,
                        modifier = Modifier
                            .statusBarsPadding()
                            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                actions = {
                    if (readyItem != null) {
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
                                    text = { Text("Edit details") },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Edit, contentDescription = null)
                                    },
                                    onClick = {
                                        overflowOpen = false
                                        showEdit = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Assign to collection") },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Folder, contentDescription = null)
                                    },
                                    onClick = {
                                        overflowOpen = false
                                        showAssign = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Move to vault") },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Lock, contentDescription = null)
                                    },
                                    onClick = {
                                        overflowOpen = false
                                        showMoveToVault = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Share link") },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Link, contentDescription = null)
                                    },
                                    enabled = !shareBusy,
                                    onClick = {
                                        overflowOpen = false
                                        createShareLink(readyItem, album = false)
                                    },
                                )
                                if (!readyItem.collectionId.isNullOrBlank()) {
                                    DropdownMenuItem(
                                        text = { Text("Share album") },
                                        leadingIcon = {
                                            Icon(Icons.Filled.Folder, contentDescription = null)
                                        },
                                        enabled = !shareBusy,
                                        onClick = {
                                            overflowOpen = false
                                            createShareLink(readyItem, album = true)
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Share file…") },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Share, contentDescription = null)
                                    },
                                    enabled = !shareBusy,
                                    onClick = {
                                        overflowOpen = false
                                        shareFile(readyItem)
                                    },
                                )
                                val sourceLink = readyItem.linkUrl
                                    .ifEmpty { readyItem.sourcePageUrl }
                                if (sourceLink.isNotEmpty()) {
                                    DropdownMenuItem(
                                        text = { Text("Share source link…") },
                                        leadingIcon = {
                                            Icon(Icons.Filled.OpenInNew, contentDescription = null)
                                        },
                                        onClick = {
                                            overflowOpen = false
                                            if (!shareText(
                                                    detailContext,
                                                    readyItem.title.ifEmpty { "ImgVault link" },
                                                    sourceLink,
                                                )
                                            ) {
                                                shareFailed = true
                                                shareNote = "Share failed: no app accepted the source link."
                                            }
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Move to trash") },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Delete, contentDescription = null)
                                    },
                                    onClick = {
                                        overflowOpen = false
                                        showDelete = true
                                    },
                                )
                            }
                        }
                    }
                        },
                    )
                }
            }
            when (val current = state) {
                DetailLoadState.Loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = BrandColors.Accent)
                }

                DetailLoadState.Missing -> DetailMessage(
                    modifier = Modifier.padding(top = 96.dp),
                    title = "This item is not in the gallery any more",
                    body = "The row was deleted, or the id does not exist in public.media_items.",
                )

                is DetailLoadState.Failed -> DetailMessage(
                    modifier = Modifier.padding(top = 96.dp),
                    title = "The item could not be loaded",
                    body = current.message,
                    actionLabel = "Retry",
                    onAction = { reloadKey++ },
                )

                is DetailLoadState.Ready -> {
                    val item = current.item
                    val onDownload: (String, String) -> Unit = { url, key ->
                        startDownload(item, url, key)
                    }
                    // Google Photos one-up layout (decompiled
                    // photo_pager_fragment + details_fragment): the
                    // media fills the whole viewport first; the info
                    // panel — a sheet with 16dp rounded top corners —
                    // sits below it in the SAME scroll, so scrolling
                    // pushes the media up and off. Chrome (toolbar,
                    // bottom action bar) floats over the media and
                    // hides on tap.
                    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                        val viewportHeight = maxHeight
                        val density = LocalDensity.current
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(detailScroll),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(viewportHeight)
                                    .background(BrandColors.BackgroundDeep),
                            ) {
                                DetailMediaCard(
                                    item = item,
                                    hosts = hosts,
                                    onDownload = onDownload,
                                    onViewScene = { showSceneViewer = true },
                                    fullViewport = true,
                                    chromeVisible = chromeVisible,
                                    onTapChrome = { chromeVisible = !chromeVisible },
                                    playerChrome = playerChrome,
                                )
                                // one tap toggles ALL chrome together
                                // (1.0.102 mockup): this layer only
                                // exists while a direct player is
                                // bound, so web-page hosts keep their
                                // own in-page controls untouched
                                if (playerChrome.player != null) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .pointerInput(currentId) {
                                                detectTapGestures(
                                                    onTap = {
                                                        chromeVisible = !chromeVisible
                                                    },
                                                )
                                            },
                                    )
                                    PlayerTransport(
                                        state = playerChrome,
                                        visible = chromeVisible,
                                        modifier = Modifier.align(Alignment.Center),
                                    )
                                }
                            }
                            // the info sheet
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        BrandColors.Background,
                                        RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                                    )
                                    .padding(horizontal = 20.dp)
                                    .padding(bottom = 110.dp),
                            ) {
                                Spacer(Modifier.height(14.dp))
                                DownloadStatusRow(state = downloadState)
                                if (shareNote != null) {
                                    Text(
                                        shareNote.orEmpty(),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (shareFailed) StatusBad else BrandColors.Muted,
                                        modifier = Modifier.padding(vertical = 8.dp),
                                    )
                                }
                                editError?.let { message ->
                                    Text(
                                        text = message,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(vertical = 6.dp),
                                    )
                                }
                                DetailSections(
                                    item = item,
                                    collection = collections.find { it.id == item.collectionId },
                                    onAssign = { showAssign = true },
                                    onDownload = onDownload,
                                    onEdit = { showEdit = true },
                                    onOpenTag = onOpenTag,
                                    retryHostKey = retryHostKey,
                                    retryNote = retryNote,
                                    retryFailed = retryFailed,
                                    onRetryHost = { hostKey -> startHostRetry(item, hostKey) },
                                )
                                Spacer(Modifier.height(18.dp))
                            }
                        }

                        // prev/next side buttons — Google Photos keeps
                        // these as centre-edge stubs (16dp margins)
                        val prevId = detailPrevId(DetailNavList.ids, currentId)
                        val nextId = detailNextId(DetailNavList.ids, currentId)
                        val position = detailPositionLabel(DetailNavList.ids, currentId)
                        AnimatedVisibility(
                            visible = chromeVisible && position.isNotEmpty(),
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.align(Alignment.CenterStart).zIndex(2f),
                        ) {
                            CircleIconButton(
                                icon = Icons.Filled.ChevronLeft,
                                description = "Previous item",
                                enabled = prevId != null,
                                onClick = { prevId?.let(::navigateTo) },
                                modifier = Modifier.padding(start = 16.dp),
                            )
                        }
                        AnimatedVisibility(
                            visible = chromeVisible && position.isNotEmpty(),
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.align(Alignment.CenterEnd).zIndex(2f),
                        ) {
                            CircleIconButton(
                                icon = Icons.Filled.ChevronRight,
                                description = "Next item",
                                enabled = nextId != null,
                                onClick = { nextId?.let(::navigateTo) },
                                modifier = Modifier.padding(end = 16.dp),
                            )
                        }

                        // bottom action bar — the photo bar: icon +
                        // label actions over a bottom gradient, the
                        // position pill rides just above it
                        AnimatedVisibility(
                            visible = chromeVisible,
                            enter = fadeIn() + slideInVertically { it / 2 },
                            exit = fadeOut() + slideOutVertically { it / 2 },
                            modifier = Modifier.align(Alignment.BottomCenter).zIndex(2f),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                if (position.isNotEmpty()) {
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xFF0C0518).copy(alpha = 0.62f),
                                        contentColor = Color.White,
                                    ) {
                                        Text(
                                            text = position,
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier.padding(
                                                horizontal = 10.dp, vertical = 5.dp,
                                            ),
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                }
                                PlayerSeekRow(state = playerChrome)
                                Box(
                                    modifier = Modifier.background(
                                        Color(0xFF0C0518).copy(alpha = 0.82f),
                                    ),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(1.dp)
                                            .background(Color.White.copy(alpha = 0.12f)),
                                    )
                                    Row(
                                        horizontalArrangement = Arrangement.SpaceEvenly,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .navigationBarsPadding()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                    ) {
                                        DetailBarAction(
                                            icon = Icons.Filled.Share,
                                            label = "Share",
                                            enabled = !shareBusy,
                                            onClick = { shareFile(item) },
                                        )
                                        DetailBarAction(
                                            icon = Icons.Filled.Edit,
                                            label = "Edit",
                                            onClick = { showEdit = true },
                                        )
                                        DetailBarAction(
                                            icon = Icons.Filled.Lock,
                                            label = "Vault",
                                            onClick = { showMoveToVault = true },
                                        )
                                        DetailBarAction(
                                            icon = Icons.Filled.Info,
                                            label = "Info",
                                            onClick = {
                                                scope.launch {
                                                    detailScroll.animateScrollTo(
                                                        with(density) {
                                                            viewportHeight.roundToPx()
                                                        },
                                                    )
                                                }
                                            },
                                        )
                                        DetailBarAction(
                                            icon = Icons.Filled.Delete,
                                            label = "Trash",
                                            onClick = { showDelete = true },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showEdit && state is DetailLoadState.Ready) {
        DetailEditSheet(
            item = (state as DetailLoadState.Ready).item,
            onDismiss = { showEdit = false },
            onSave = ::saveEdits,
        )
    }

    createdShareLink?.let { link ->
        ShareLinkDialog(link = link, onDismiss = { createdShareLink = null })
    }

    if (showAssign && state is DetailLoadState.Ready) {
        val item = (state as DetailLoadState.Ready).item
        AssignToCollectionDialog(
            item = item,
            collections = collections,
            onDismiss = { showAssign = false },
            onAssign = { collectionId ->
                scope.launch {
                    try {
                        ServiceLocator.collectionsRepository.assignToCollection(currentId, collectionId)
                        showAssign = false
                        reloadKey++
                    } catch (e: Exception) {
                        // the dialog stays open with the reason — the
                        // item is untouched, so the user can retry
                        assignError = e.message ?: "Assign failed."
                    }
                }
            },
            error = assignError,
            onErrorDismissed = { assignError = null },
        )
    }

    // the 3D viewer covers the whole detail screen; closing it
    // lands back here with prev/next exactly where they were
    if (showSceneViewer && readyItem != null && readyItem.isScene) {
        SceneViewerOverlay(
            item = readyItem,
            onClose = { showSceneViewer = false },
        )
    }

    if (showMoveToVault) {
        AlertDialog(
            onDismissRequest = { if (!moving) showMoveToVault = false },
            title = { Text("Move to vault?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "The file is encrypted and uploaded as a vault blob, the plaintext columns are blanked, and the item leaves the gallery. The vault must be unlocked — a locked vault fails loudly instead of doing nothing.")
                    if (readyItem?.isLink != true) {
                        com.imgvault.app.ui.vault.VaultHostPicker(
                            selected = moveVaultHosts,
                            plainBytes = readyItem?.fileSize ?: 0L,
                            onSelectedChange = { moveVaultHosts = it },
                        )
                    }
                    moveWarning?.let { warning ->
                        Text(
                            text = warning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    moveError?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !moving,
                    onClick = {
                        if (moveWarning != null) {
                            showMoveToVault = false
                            moveWarning = null
                            onBack()
                            return@TextButton
                        }
                        scope.launch {
                            moving = true
                            moveError = null
                            try {
                                val warnings = ServiceLocator.vaultMoveRunner
                                    .moveToVault(currentId, moveVaultHosts)
                                if (warnings.isEmpty()) {
                                    showMoveToVault = false
                                    onBack()
                                } else {
                                    // partial success, loud: item is
                                    // vaulted, these legs failed
                                    moveWarning = "Moved to vault, but: " +
                                        warnings.joinToString("; ")
                                }
                            } catch (e: Exception) {
                                moveError = e.message ?: "Move to vault failed."
                            } finally {
                                moving = false
                            }
                        }
                    },
                ) { Text(if (moveWarning != null) "Done" else "Move to vault") }
            },
            dismissButton = {
                TextButton(
                    enabled = !moving,
                    onClick = {
                        val wasWarning = moveWarning != null
                        showMoveToVault = false
                        moveWarning = null
                        if (wasWarning) onBack()
                    },
                ) { Text(if (moveWarning != null) "Close" else "Cancel") }
            },
        )
    }

    if (showDelete) {
        AlertDialog(
            onDismissRequest = { if (!deleting) showDelete = false },
            title = { Text("Move to trash?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "The item stays in Trash until you delete it forever. The host copies are only removed on a permanent delete.")
                    deleteError?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !deleting,
                    onClick = {
                        scope.launch {
                            deleting = true
                            deleteError = null
                            try {
                                val moved = ServiceLocator.galleryRepository.moveToTrash(currentId)
                                if (moved) {
                                    showDelete = false
                                    onBack()
                                } else {
                                    deleteError = "That item is already in trash, or it is gone."
                                }
                            } catch (e: Exception) {
                                deleteError = e.message ?: "Move to trash failed."
                            } finally {
                                deleting = false
                            }
                        }
                    },
                ) { Text("Move to trash") }
            },
            dismissButton = {
                TextButton(enabled = !deleting, onClick = { showDelete = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun AssignToCollectionDialog(
    item: MediaItem,
    collections: List<Collection>,
    onDismiss: () -> Unit,
    onAssign: (String?) -> Unit,
    error: String?,
    onErrorDismissed: () -> Unit,
) {
    // null = "No collection" — removing the item from its collection.
    // The extension's detail editor offers the same first option
    // (GalleryPage.jsx:5148).
    var selected by remember(item.id, item.collectionId) {
        mutableStateOf<String?>(item.collectionId)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Assign to collection") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (collections.isEmpty()) {
                    Text(
                        text = "No collections yet — create one from the Collections screen first.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                    item {
                        CollectionOption(
                            label = "No collection",
                            selected = selected == null,
                            onClick = { selected = null },
                        )
                    }
                    items(collections, key = { it.id }) { collection ->
                        CollectionOption(
                            label = "${collection.name} (${collection.imageCount})",
                            selected = selected == collection.id,
                            onClick = { selected = collection.id },
                        )
                    }
                }
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onErrorDismissed()
                onAssign(selected)
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun CollectionOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZoomableImage(
    item: MediaItem,
    provider: String,
    onDownload: (url: String, sourceKey: String) -> Unit,
    modifier: Modifier = Modifier,
    onTapChrome: () -> Unit = {},
) {
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
            val next = (scale * zoomChange).coerceIn(1f, MAX_SCALE)
        scale = next
        offset = if (next > 1f) offset + panChange else Offset.Zero
    }

    // the host that actually holds the file — the preferred host first,
    // then any other host with a link (MediaItem.displayImage). When the
    // picture comes from another host the label says so, like the web
    // image modal ("Showing from X — Y has no link for this image").
    val link = item.displayImage(provider)
    val url = link?.url.orEmpty()
    // Parity #34: detail walks the SAME candidate chain + heal as
    // the gallery tile (rememberHealedImage) — the full-size display
    // URL rides first so zoom never starts from a thumbnail, then
    // host thumb/full/poster/source behind it, then the TeraBox
    // mint. A dead first URL advances the chain instead of leaving
    // a broken pane; exhaustion names the reason with a Retry.
    val healed = rememberHealedImage(
        item = item,
        provider = provider,
        firstCandidates = listOf(url),
    )
    val current = healed.currentCandidate
    Column(modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                current == null -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = healed.failureReason(),
                        style = MaterialTheme.typography.titleMedium,
                        color = BrandColors.OnBackground,
                    )
                    if (healed.refreshNeedsLogin) {
                        Text(
                            text = "The TeraBox session needs a fresh login — " +
                                "Settings → TeraBox.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = BrandColors.Muted,
                        )
                    }
                    if (healed.showActions) {
                        TextButton(onClick = healed::retry) { Text("Retry") }
                    }
                    Spacer(Modifier.weight(1f))
                }

                else -> {
                    coil.compose.SubcomposeAsyncImage(
                        model = current,
                        contentDescription = item.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            // Pinch always belongs to the image; pan
                            // only while zoomed. A one-finger drag at
                            // scale 1 is the page scroll that pushes
                            // the media up to the details — consuming
                            // it here would trap the user on the photo
                            // (Google Photos orthogonal scroll).
                            .transformable(transformState, canPan = { scale > 1f })
                            .pointerInput(item.id) {
                                detectTapGestures(
                                    onTap = { onTapChrome() },
                                    onDoubleTap = {
                                        if (scale > 1.05f) {
                                            scale = 1f
                                            offset = Offset.Zero
                                        } else {
                                            scale = DOUBLE_TAP_SCALE
                                            offset = Offset.Zero
                                        }
                                    },
                                )
                            }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                        loading = {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = BrandColors.Accent)
                            }
                        },
                        error = {
                            healed.onCandidateFailed()
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(color = BrandColors.Accent)
                            }
                        },
                    )

                    if (scale > ZOOM_BADGE_THRESHOLD) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(12.dp),
                        ) {
                            TextButton(onClick = { scale = 1f; offset = Offset.Zero }) {
                                Text("${formatScale(scale)}x")
                            }
                        }
                    }
                }
            }
        }
    }
}

/** download progress / success / loud failure, under the Download button */
@Composable
private fun DownloadStatusRow(state: DownloadState) {
    when (state) {
        DownloadState.Idle -> Unit
        is DownloadState.Downloading -> Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val progress = if (state.totalBytes > 0) {
                state.bytesRead.toFloat() / state.totalBytes.toFloat()
            } else {
                null
            }
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text(
                    text = "Downloading… ${formatBytes(state.bytesRead)} of ${formatBytes(state.totalBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = "Downloading… ${formatBytes(state.bytesRead)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        is DownloadState.Done -> Text(
            text = "Saved to Downloads/ImgVault/${state.fileName}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        is DownloadState.Failed -> Text(
            text = "Download failed: ${state.message}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.1f GB", mb / 1024.0)
}

/**
 * The video player with a per-host source picker — the web video modal's
 * behaviour (`GalleryPage.jsx` `renderModalSourcePicker` /
 * `renderModalSourceSwitcher`): the preferred host plays first; on failure
 * a loud picker lists every host that holds the file; while playing, a
 * "Playing from X" row offers the other hosts as one-click switches.
 * The Download button saves the file that is actually playing.
 */
@Composable
private fun VideoPane(
    item: MediaItem,
    provider: String,
    onDownload: (url: String, sourceKey: String) -> Unit,
    modifier: Modifier = Modifier,
    playerChrome: PlayerChromeState? = null,
) {
    // every host with a playable link, preferred host first
    val sources = remember(item, provider) { item.videoSources(provider) }
    var sourceOverride by remember(item.id) { mutableStateOf<String?>(null) }
    var failed by remember(item.id) { mutableStateOf<VideoFailure?>(null) }
    // a retry of the same source must re-run the player even though the
    // URL is unchanged — the picker increments this on every pick
    var retryKey by remember(item.id) { mutableIntStateOf(0) }

    val current = sourceOverride?.let { key -> sources.find { it.sourceKey == key } }
        ?: sources.firstOrNull()
    val failure = failed

    // A stored TeraBox dlink expires in 8h, so mint a fresh one when the
    // playing host is TeraBox — the player AND the Download button share
    // this URL, so a download never fetches the stale link the player
    // just refused (error 31360 "expire time out error").
    val fsId = item.teraboxFsId
    val freshDlink by produceState<String?>(initialValue = null, fsId, item.title, current?.sourceKey) {
        value = if (current?.sourceKey == "terabox" && fsId.isNotEmpty()) {
            runCatching {
                ServiceLocator.teraBoxClient.resolveDlink(fsId, item.title)
            }.getOrNull()
        } else {
            null
        }
    }
    val effectiveUrl = freshDlink ?: current?.url.orEmpty()

    Column(modifier = modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                sources.isEmpty() -> DetailMessage(
                    title = "This video has no video host link",
                    body = "No video host link exists for this item — Filemoon, UDrop, TeraBox and Telegram all " +
                        "have nothing for it. Open it from the extension.",
                    modifier = Modifier.fillMaxSize(),
                )

                failure != null -> SourcePicker(
                    item = item,
                    sources = sources,
                    failure = failure,
                    onPick = { key ->
                        failed = null
                        sourceOverride = key
                        retryKey++
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                current != null -> VideoPlayer(
                    item = item,
                    url = effectiveUrl,
                    retryKey = retryKey,
                    playerChrome = playerChrome,
                    onFailed = { message ->
                        failed = VideoFailure(current.sourceKey, hostLabel(current.sourceKey), message)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (current != null) {
            SourceSwitcherRow(
                sources = sources,
                current = current,
                onSwitch = { key ->
                    failed = null
                    sourceOverride = key
                    retryKey++
                },
            )
        }
    }
}

/** the loud picker: names the host that failed, lists every playable host */
@Composable
private fun SourcePicker(
    item: MediaItem,
    sources: List<com.imgvault.app.data.model.HostLink>,
    failure: VideoFailure,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // the failed host's watch page, for "Open on X" — the raw host link,
    // not the playable URL (which may be a direct file link).
    val failedWatch = item.videoHosts[failure.sourceKey]
        ?.let { it.url.ifEmpty { it.displayUrl } }.orEmpty()
    Column(
        modifier = modifier.padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = "${failure.label} failed to load this video", style = MaterialTheme.typography.titleMedium)
        Text(
            text = if (failure.message.isNotBlank()) failure.message
            else "The file may be gone from that host. Pick another source to play from.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 8.dp),
        ) {
            sources.forEach { source ->
                Button(
                    onClick = { onPick(source.sourceKey) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Play from ${hostLabel(source.sourceKey)}")
                }
            }
        }
        if (failedWatch.isNotEmpty()) {
            val context = LocalContext.current
            TextButton(onClick = { openExternalUrl(context, failedWatch) }) {
                Text("Open on ${failure.label}")
            }
        }
    }
}

/** "Playing from X" + one-click switches to the other playable hosts */
@Composable
private fun SourceSwitcherRow(
    sources: List<com.imgvault.app.data.model.HostLink>,
    current: com.imgvault.app.data.model.HostLink,
    onSwitch: (String) -> Unit,
) {
    val others = sources.filter { it.sourceKey != current.sourceKey }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Playing from ${hostLabel(current.sourceKey)}",
            style = MaterialTheme.typography.labelMedium,
        )
        others.forEach { source ->
            TextButton(onClick = { onSwitch(source.sourceKey) }) {
                Text(hostLabel(source.sourceKey))
            }
        }
    }
}

/** the player for one host: a direct file link in ExoPlayer, a watch page in a WebView */
@Composable
private fun VideoPlayer(
    item: MediaItem,
    url: String,
    retryKey: Int,
    onFailed: (String) -> Unit,
    modifier: Modifier = Modifier,
    playerChrome: PlayerChromeState? = null,
) {
    val context = LocalContext.current
    when {
        url.isEmpty() -> DetailMessage(
            title = "This video has no video host link",
            body = "No video host link exists for this item — Filemoon, UDrop and Telegram all " +
                "have nothing for it. Open it from the extension.",
            modifier = modifier,
        )

        // a host that serves the FILE can be played right here. A TeraBox
        // dlink IS the file even though its path has no .mp4 ending
        // (dm-d.terabox.com/file/<hash>?sign=...), so it counts as direct.
        isDirectMediaUrl(url) || isTeraBoxDlink(url) -> {
            val exoPlayer = remember(item.id) { ExoPlayer.Builder(context).build() }

            DisposableEffect(exoPlayer) {
                playerChrome?.bind(exoPlayer)
                onDispose {
                    playerChrome?.unbind(exoPlayer)
                    exoPlayer.release()
                }
            }

            // the listener is re-registered when the playing source
            // changes, so the failure names the host that actually failed
            DisposableEffect(exoPlayer, url) {
                val listener = object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        onFailed(error.message ?: "playback failed: ${error::class.java.simpleName}")
                    }
                }
                exoPlayer.addListener(listener)
                onDispose { exoPlayer.removeListener(listener) }
            }

            LaunchedEffect(url, retryKey) {
                exoPlayer.setMediaItem(Media3Item.fromUri(url))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }

            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        // custom transport (PlayerChrome) is the
                        // only controller layer — the built-in one
                        // hid/showed on its own tap and timer
                        useController = false
                        this.player = exoPlayer
                    }
                },
                update = { view -> view.player = exoPlayer },
                modifier = modifier.fillMaxSize(),
            )
        }

        // a host that serves a PAGE plays in an in-app WebView instead of
        // the external browser: the page IS the player, and the WebView
        // carries the TeraBox session cookie so it loads logged-in.
        else -> WebVideoPane(
            url = url,
            onFailed = onFailed,
            modifier = modifier,
        )
    }
}

/**
 * Plays a video whose host only serves a web page (TeraBox watch page,
 * Filemoon, UDrop) inside the app, in a WebView seeded with the stored
 * TeraBox session cookie. Same cookie rules as the session refresher:
 * sanitized (dedupe + drop g_state), seeded for every terabox host.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebVideoPane(
    url: String,
    onFailed: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.userAgentString =
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
                webViewClient = object : WebViewClient() {
                    // stay in-app: never hand a link to the external browser
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest?,
                    ): Boolean {
                        return false
                    }

                    // a watch page that fails to load is a playback failure
                    // like any other — the picker names the host and offers
                    // the rest. Subresource failures (ads, trackers) are
                    // not the page failing, so only the main frame counts.
                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            onFailed("the watch page failed to load (${error?.description ?: "unknown error"})")
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            onFailed("the watch page answered HTTP ${errorResponse?.statusCode ?: "?"}")
                        }
                    }
                }
                // Seed the stored TeraBox session cookie so the watch page
                // loads logged-in (sanitized + all hosts, refresher rules).
                // teraboxCookie is a synchronous SecureStore read.
                val raw = ServiceLocator.settings.teraboxCookie.orEmpty()
                if (raw.contains("ndus=")) {
                    val byName = linkedMapOf<String, String>()
                    raw.split(";").forEach { part ->
                        val q = part.trim()
                        val eq = q.indexOf("=")
                        if (eq > 0) {
                            val name = q.substring(0, eq).trim()
                            if (name.isNotEmpty() && name != "g_state") {
                                byName[name] = q.substring(eq + 1).trim()
                            }
                        }
                    }
                    CookieManager.getInstance().setAcceptCookie(true)
                    listOf(
                        "https://www.terabox.com",
                        "https://dm.terabox.com",
                        "https://terabox.com",
                    ).forEach { host ->
                        byName.forEach { (n, v) ->
                            CookieManager.getInstance().setCookie(host, "$n=$v")
                        }
                    }
                    CookieManager.getInstance().flush()
                }
                loadUrl(url)
            }
        },
        modifier = modifier.fillMaxSize(),
    )
}

/**
 * Does this URL hand over the file itself?
 *
 * Filemoon and UDrop answer with a web page that plays the video, so the
 * player would only get HTML. A link that ends in a media file name is the
 * real thing.
 */
private fun isDirectMediaUrl(url: String): Boolean {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return MEDIA_FILE_ENDINGS.any { path.endsWith(it) }
}

/** A TeraBox dlink serves the file itself, extension or not. */
private fun isTeraBoxDlink(url: String): Boolean {
    val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
    return host == "dm-d.terabox.com" || host == "dm.terabox.com" ||
        host.endsWith(".dm-d.terabox.com") || host.endsWith(".dm.terabox.com")
}

private val MEDIA_FILE_ENDINGS = listOf(
    ".mp4", ".webm", ".m3u8", ".mov", ".m4v", ".mkv", ".mp3", ".m4a", ".ogv",
    ".opus", ".flac", ".wav", ".ogg", ".oga", ".aac", ".m4b", ".weba", ".aif", ".aiff",
)

/**
 * A link item in the detail view: title + favicon + the preview image
 * from the chain (linkPreviewImageUrl → previewImageUrl → ogImage →
 * thumbnailUrl — the favicon is never the preview image), the URL, and
 * an "Open link" button. A preview that fails to load triggers ONE
 * self-healing refresh (7-day gate, session claim — see
 * LinkPreviewRefresher); a healed preview reloads the item.
 */
@Composable
private fun LinkPane(
    item: MediaItem,
    provider: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val targetUrl = item.linkTargetUrl
    var faviconFailed by remember(item.id) { mutableStateOf(false) }
    var openError by remember(item.id) { mutableStateOf<String?>(null) }
    var copyNote by remember(item.id) { mutableStateOf<String?>(null) }
    // Parity #34: the preview walks the tile's candidate chain +
    // heal (rememberHealedImage) — stored preview chain first, then
    // host/source, then the plain→rendered re-scrape. The old pane
    // loaded ONE preview URL and healed only on its failure.
    val healed = rememberHealedImage(item = item, provider = provider)
    val previewUrl = healed.currentCandidate

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (item.faviconUrl.isNotEmpty() && !faviconFailed) {
                AsyncImage(
                    model = item.faviconUrl,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    onError = { faviconFailed = true },
                )
            } else {
                Icon(Icons.Filled.Link, contentDescription = null)
            }
            Text(
                text = item.title.ifBlank { targetUrl.ifBlank { "Link" } },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }
        if (targetUrl.isNotEmpty()) {
            Text(
                text = targetUrl,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (previewUrl != null) {
            coil.compose.SubcomposeAsyncImage(
                model = previewUrl,
                contentDescription = item.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp),
                error = {
                    healed.onCandidateFailed()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = BrandColors.Accent)
                    }
                },
            )
        } else {
            // the 2.19.37 placeholder: a link with no real preview image
            // shows the honest Link icon, never a stretched favicon —
            // with the heal's exact reason and a Retry under it.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Filled.Link,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = healed.failureReason(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = BrandColors.Muted,
                )
                if (healed.showActions) {
                    TextButton(onClick = healed::retry) { Text("Retry") }
                }
            }
        }
        if (item.description.isNotBlank()) {
            Text(
                text = item.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (targetUrl.isEmpty()) {
            Text(
                text = "This link item has no URL stored — there is nothing to open.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    openError = null
                    if (!openExternalUrl(context, targetUrl)) {
                        openError = "That link could not be opened: $targetUrl"
                    }
                }) {
                    Text("Open link")
                }
                // parity #35: copy the URL without opening it
                androidx.compose.material3.OutlinedButton(onClick = {
                    copyNote = if (copyToClipboard(context, "ImgVault link", targetUrl)) {
                        "Link copied"
                    } else {
                        "Copy failed — the clipboard refused it"
                    }
                }) {
                    Text("Copy link")
                }
            }
            copyNote?.let { note ->
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                )
            }
            openError?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * The media card: the player/image/link pane in a rounded frame at
 * the item's own aspect, with the served-by pill (the host that
 * actually answered, never silently another host's file) and the
 * duration pill for video.
 */
@Composable
private fun DetailMediaCard(
    item: MediaItem,
    hosts: HostDefaults,
    onDownload: (url: String, sourceKey: String) -> Unit,
    onViewScene: () -> Unit = {},
    fullViewport: Boolean = false,
    chromeVisible: Boolean = true,
    onTapChrome: () -> Unit = {},
    playerChrome: PlayerChromeState? = null,
) {
    val servingHost = when {
        item.isLink -> null
        item.isVideo || item.isAudio -> item.displayVideo(hosts.video)?.sourceKey
        else -> item.displayImage(hosts.image)?.sourceKey
    }
    if (item.isLink) {
        // a link pane is text + preview + button — natural height in
        // a card, never clipped into a media aspect box. In the
        // full-viewport layout the card centres in the viewport.
        Box(
            modifier = if (fullViewport) {
                Modifier.fillMaxSize().padding(horizontal = 20.dp)
            } else {
                Modifier.fillMaxWidth()
            },
            contentAlignment = Alignment.Center,
        ) {
            BrandCard {
                LinkPane(item = item, provider = hosts.image)
            }
        }
        return
    }
    Column(modifier = if (fullViewport) Modifier.fillMaxSize() else Modifier) {
    Box(
        modifier = if (fullViewport) {
            // Google Photos one-up: media fills the viewport, Fit on
            // the deep background, never cropped (1.0.82 lesson)
            Modifier.fillMaxSize().background(BrandColors.BackgroundDeep)
        } else {
            Modifier
                .fillMaxWidth()
                .aspectRatio(detailMediaAspectRatio(item.width, item.height))
                .clip(RoundedCornerShape(20.dp))
                .background(BrandColors.SurfaceVariant)
        },
    ) {
        when {
            item.isVideo || item.isAudio -> VideoPane(
                item = item,
                provider = hosts.video,
                onDownload = onDownload,
                // leave room for counter + seekbar + action bar
                // so the source switcher never slides under them
                modifier = if (fullViewport) {
                    Modifier.padding(bottom = 176.dp)
                } else {
                    Modifier
                },
                playerChrome = playerChrome,
            )
            // 3D scene: texture picture + the real splat viewer
            // entry (parity #2) — tap the card or the button.
            item.isScene -> ScenePane(item = item, onViewScene = onViewScene)
            else -> ZoomableImage(
                item = item,
                provider = hosts.image,
                onDownload = onDownload,
                onTapChrome = onTapChrome,
            )
        }
        if (servingHost != null && chromeVisible) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF0C0518).copy(alpha = 0.62f),
                contentColor = Color.White,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(
                        start = 12.dp,
                        top = if (fullViewport) 108.dp else 12.dp,
                    ),
            ) {
                Text(
                    text = "Served by ${hostLabel(servingHost)}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
        if ((item.isVideo || item.isAudio) && item.durationLabel.isNotEmpty() && chromeVisible) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF0C0518).copy(alpha = 0.62f),
                contentColor = Color.White,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(
                        end = 12.dp,
                        top = if (fullViewport) 108.dp else 12.dp,
                    ),
            ) {
                Text(
                    text = item.durationLabel,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }
    // The fallback note lives BELOW the card (1.0.82) — inside the
    // aspect box it stole height from the image itself.
    val preferredKey = hosts.image.trim().lowercase()
    if (!item.isVideo && !item.isAudio && !item.isScene &&
        servingHost != null && servingHost != preferredKey
    ) {
        Text(
            text = "Showing from ${hostLabel(servingHost)} — ${hostLabel(preferredKey)} has no link for this image",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
    }
    }
}

/**
 * A 3D scene's media card: the stored texture as the picture (when
 * the bundle had one) under a scene mark and the View in 3D entry
 * (parity #2 — the shared Spark splat viewer, bundled). Tapping
 * anywhere on the card opens it too. The scene file / texture /
 * config rows live in File & dates below.
 */
@Composable
private fun ScenePane(item: MediaItem, onViewScene: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable { onViewScene() },
    ) {
        if (item.textureUrl.isNotEmpty()) {
            AsyncImage(
                model = item.textureUrl,
                contentDescription = "Scene texture",
                modifier = Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            )
        }
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Filled.ViewInAr,
                contentDescription = null,
                tint = BrandColors.AccentSoft,
                modifier = Modifier.size(44.dp),
            )
            Text(
                "3D scene",
                style = MaterialTheme.typography.titleMedium,
                color = BrandColors.OnBackground,
            )
            Button(
                onClick = onViewScene,
                shape = RoundedCornerShape(16.dp),
            ) {
                Icon(
                    Icons.Filled.ViewInAr,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    "View in 3D",
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

/**
 * Everything under the media — the extension's full field set
 * (1.0.67): title, description, meta chips, tags + collection,
 * host copies with per-host detail, source, file & dates,
 * technical. Editing (parity #32) opens the edit sheet from the
 * title row / overflow; collection Change is wired and stays.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailSections(
    item: MediaItem,
    collection: Collection?,
    onAssign: () -> Unit,
    onDownload: (url: String, sourceKey: String) -> Unit,
    onEdit: () -> Unit = {},
    onOpenTag: (String) -> Unit = {},
    retryHostKey: String? = null,
    retryNote: String? = null,
    retryFailed: Boolean = false,
    onRetryHost: (String) -> Unit = {},
) {
    val context = LocalContext.current
    // parity #35: copy feedback, named — a copy that silently did
    // nothing would be a lie by omission
    var copyNote by remember(item.id) { mutableStateOf<String?>(null) }
    fun copyUrl(label: String, url: String) {
        copyNote = if (copyToClipboard(context, label, url)) {
            "$label copied"
        } else {
            "Copy failed — the clipboard refused it"
        }
    }
    Spacer(Modifier.height(16.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = item.title.ifBlank { item.fileName.ifBlank { "Untitled" } },
            style = MaterialTheme.typography.headlineSmall,
            color = BrandColors.OnBackground,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onEdit) {
            Icon(
                Icons.Filled.Edit,
                contentDescription = null,
                tint = BrandColors.AccentSoft,
                modifier = Modifier.size(18.dp),
            )
            Text(
                "Edit",
                color = BrandColors.AccentSoft,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
    if (item.description.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(
            text = item.description,
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Muted,
        )
    }
    Spacer(Modifier.height(12.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        detailChips(item).forEach { chip ->
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color.White.copy(alpha = 0.06f),
                modifier = Modifier.border(
                    1.dp,
                    Color.White.copy(alpha = 0.1f),
                    RoundedCornerShape(16.dp),
                ),
            ) {
                Text(
                    text = chip,
                    style = MaterialTheme.typography.labelMedium,
                    color = BrandColors.Muted,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }

    SectionLabel("Tags & collection")
    BrandCard {
        Column(modifier = Modifier.padding(14.dp)) {
            if (item.tags.isEmpty()) {
                Text(
                    text = "No tags",
                    style = MaterialTheme.typography.bodyMedium,
                    color = BrandColors.Faint,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item.tags.forEach { tag ->
                        // tap scopes the gallery to this exact tag (#22)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = BrandColors.SurfaceVariant,
                            modifier = Modifier.clickable { onOpenTag(tag) },
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelLarge,
                                color = BrandColors.OnBackground,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(13.dp),
                    color = BrandColors.SurfaceVariant,
                    modifier = Modifier.size(42.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Folder,
                            contentDescription = null,
                            tint = BrandColors.AccentSoft,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = collection?.name ?: "No collection",
                        style = MaterialTheme.typography.titleSmall,
                        color = BrandColors.OnBackground,
                    )
                    Text(
                        text = if (collection != null) {
                            "Collection · ${collection.imageCount} items"
                        } else {
                            "Not in a collection"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Muted,
                    )
                }
                TextButton(onClick = onAssign) {
                    Text(
                        if (item.collectionId != null) "Change" else "Add",
                        color = BrandColors.AccentSoft,
                    )
                }
            }
        }
    }

    val hostCopies = detailHostCopies(
        item,
        missingHostRetryConfigFromSettings(),
    )
    if (hostCopies.isNotEmpty()) {
        SectionLabel("Host copies")
        BrandCard {
            hostCopies.forEachIndexed { index, copy ->
                if (index > 0) CardDivider(startIndentDp = 68)
                HostCopyRowView(
                    copy = copy,
                    retrying = retryHostKey == copy.key,
                    retryBusy = retryHostKey != null,
                    onOpen = {
                        if (!openExternalUrl(context, copy.openUrl)) {
                            copyNote = "That link could not be opened: ${copy.openUrl}"
                        }
                    },
                    onCopy = { copyUrl("${copy.label} link", copy.openUrl) },
                    onDownload = { onDownload(copy.downloadUrl, copy.key) },
                    onRetry = { onRetryHost(copy.key) },
                )
            }
        }
        retryNote?.let { note ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp),
            ) {
                if (retryHostKey != null) {
                    CircularProgressIndicator(
                        color = BrandColors.Accent,
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (retryFailed) StatusBad else BrandColors.Muted,
                )
            }
        }
    }

    copyNote?.let { note ->
        Text(
            text = note,
            style = MaterialTheme.typography.bodySmall,
            color = BrandColors.Muted,
            modifier = Modifier.padding(top = 8.dp),
        )
    }

    val sourceRows = detailSourceRows(item)
    if (sourceRows.isNotEmpty()) {
        SectionLabel("Source")
        BrandCard {
            sourceRows.forEachIndexed { index, row ->
                if (index > 0) CardDivider()
                DetailRowView(
                    row = row,
                    onOpen = {
                        if (!openExternalUrl(context, row.openUrl)) {
                            copyNote = "That link could not be opened: ${row.openUrl}"
                        }
                    },
                    onCopy = { copyUrl("${row.label} link", row.openUrl) },
                )
            }
        }
    }

    SectionLabel("File & dates")
    BrandCard {
        detailFileRows(item).forEachIndexed { index, row ->
            if (index > 0) CardDivider()
            DetailRowView(row = row, onOpen = { openExternalUrl(context, row.openUrl) })
        }
    }

    SectionLabel("Technical")
    BrandCard {
        detailTechnicalRows(item).forEachIndexed { index, row ->
            if (index > 0) CardDivider()
            DetailRowView(row = row, onOpen = {})
        }
    }
}

@Composable
private fun HostCopyRowView(
    copy: HostCopyRow,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onDownload: () -> Unit,
    retrying: Boolean = false,
    retryBusy: Boolean = false,
    onRetry: () -> Unit = {},
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        HostTile(hostKey = copy.key, greyed = !copy.stored)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = copy.label,
                style = MaterialTheme.typography.titleSmall,
                color = if (copy.stored) BrandColors.OnBackground else BrandColors.Faint,
            )
            Text(
                text = copy.statusLine,
                style = MaterialTheme.typography.bodySmall,
                color = if (copy.stored) StatusOk else StatusBad,
                maxLines = 2,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            if (copy.detailLine.isNotEmpty()) {
                Text(
                    text = copy.detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Faint,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        if (copy.openUrl.isNotEmpty()) {
            DetailActionButton(
                icon = Icons.Filled.OpenInNew,
                description = "Open on ${copy.label}",
                onClick = onOpen,
            )
            Spacer(Modifier.width(8.dp))
            DetailActionButton(
                icon = Icons.Filled.ContentCopy,
                description = "Copy ${copy.label} link",
                onClick = onCopy,
            )
            Spacer(Modifier.width(8.dp))
        }
        if (copy.downloadUrl.isNotEmpty()) {
            DetailActionButton(
                icon = Icons.Filled.Download,
                description = "Download from ${copy.label}",
                onClick = onDownload,
            )
        }
        if (!copy.stored) {
            // The missing-host Resolve button. The retry plumbing
            // (eligibility, source, runner, note) shipped in 1.0.77
            // but this button was never rendered, so a Missing row
            // said "Retry uploads from X" with nothing to tap
            // (found 2026-12-19). Ineligible rows keep the button
            // disabled with the reason already named in the detail
            // line — never silently absent.
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onRetry,
                enabled = copy.retryEligible && !retryBusy,
                shape = RoundedCornerShape(13.dp),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = BrandColors.Violet,
                    contentColor = Color.White,
                    disabledContainerColor = Color.White.copy(alpha = 0.08f),
                    disabledContentColor = BrandColors.Faint,
                ),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 14.dp, vertical = 8.dp,
                ),
            ) {
                if (retrying) {
                    CircularProgressIndicator(
                        color = Color.White,
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Resolving…", style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Resolve", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** one Google-Photos-style bottom-bar action: icon over label */
@Composable
private fun DetailBarAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (enabled) Color.White else BrandColors.Faint,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (enabled) Color.White else BrandColors.Faint,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun DetailActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(13.dp),
        color = Color.White.copy(alpha = 0.06f),
        modifier = Modifier
            .size(42.dp)
            .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(13.dp))
            .clickable(onClick = onClick),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon,
                contentDescription = description,
                tint = BrandColors.OnBackground,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun DetailRowView(
    row: DetailRow,
    onOpen: () -> Unit,
    onCopy: (() -> Unit)? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            text = row.label,
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Faint,
            modifier = Modifier.width(118.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = row.value,
                style = MaterialTheme.typography.bodyMedium,
                color = BrandColors.OnBackground,
            )
            if (row.note.isNotEmpty()) {
                Text(
                    text = row.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Faint,
                )
            }
        }
        if (row.openUrl.isNotEmpty()) {
            DetailActionButton(
                icon = Icons.Filled.Link,
                description = "Open ${row.label}",
                onClick = onOpen,
            )
            if (onCopy != null) {
                Spacer(Modifier.width(8.dp))
                DetailActionButton(
                    icon = Icons.Filled.ContentCopy,
                    description = "Copy ${row.label} link",
                    onClick = onCopy,
                )
            }
        }
    }
}

@Composable
private fun DetailMessage(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (actionLabel != null && onAction != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

private fun formatScale(scale: Float): String = String.format(Locale.US, "%.1f", scale)

private const val MAX_SCALE = 8f
private const val DOUBLE_TAP_SCALE = 2.5f
private const val ZOOM_BADGE_THRESHOLD = 1.05f
