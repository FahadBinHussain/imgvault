@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.vault

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import coil.compose.SubcomposeAsyncImage
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.VaultBlobDataSource
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultPreview
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.PlayerChromeState
import com.imgvault.app.ui.common.PlayerSeekRow
import com.imgvault.app.ui.common.PlayerTransport
import com.imgvault.app.ui.common.rememberPlayerChromeState
import com.imgvault.app.ui.gallery.detailNextId
import com.imgvault.app.ui.gallery.detailPositionLabel
import com.imgvault.app.ui.gallery.detailPrevId
import com.imgvault.app.ui.grid.TileFallback
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * One vault item, full screen.
 *
 * The picture is the preview the app decrypted itself — the encrypted blob
 * lives on the vault host, and that host is not always reachable from a phone.
 * Every state says what is happening: a spinner while it loads, the reason it
 * could not be read when it cannot, and the metadata of the item below the
 * picture.
 *
 * A video is NOT its preview: the preview is only a still, so a video item
 * plays its decrypted blob with the player — the still is the poster while
 * the blob downloads, never the end of the story.
 */
@Composable
fun VaultDetailScreen(
    itemId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: VaultDetailViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val video by viewModel.video.collectAsStateWithLifecycle()
    val deleted by viewModel.deleted.collectAsStateWithLifecycle()
    val deleteError by viewModel.deleteError.collectAsStateWithLifecycle()
    val restored by viewModel.restored.collectAsStateWithLifecycle()
    val fullImage by viewModel.fullImage.collectAsStateWithLifecycle()
    val fullImageError by viewModel.fullImageError.collectAsStateWithLifecycle()
    val download by viewModel.download.collectAsStateWithLifecycle()
    val restoreError by viewModel.restoreError.collectAsStateWithLifecycle()
    var showDelete by remember { mutableStateOf(false) }
    var showRestore by remember { mutableStateOf(false) }
    // prev/next (parity #33) walks the visible vault list the grid
    // handed over; the route id is only where the walk starts
    var currentId by remember(itemId) { mutableStateOf(itemId) }
    var chromeVisible by remember(currentId) { mutableStateOf(true) }
    val playerChrome = rememberPlayerChromeState(currentId)
    val detailScroll = remember(currentId) { ScrollState(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(currentId) { viewModel.load(currentId) }
    LaunchedEffect(deleted) { if (deleted) onBack() }
    LaunchedEffect(restored) { if (restored) onBack() }

    // Google Photos one-up layout, same as gallery detail: media
    // fills the viewport, the info sheet below pushes it up on
    // scroll, chrome floats over the media and hides on tap
    BrandPageBackground(modifier = modifier) {
        Box(modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val viewportHeight = maxHeight
                val density = LocalDensity.current
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(detailScroll),
                ) {
                    when (val current = state) {
                        is VaultDetailState.Ready -> VaultDetailContent(
                            current.item, current.preview, video,
                            fullImage = fullImage,
                            fullImageError = fullImageError,
                            download = download,
                            onDownload = viewModel::downloadToDevice,
                            viewportHeight = viewportHeight,
                            onTapChrome = { chromeVisible = !chromeVisible },
                            chromeVisible = chromeVisible,
                            playerChrome = playerChrome,
                        )

                        else -> Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(viewportHeight)
                                .background(BrandColors.BackgroundDeep),
                            contentAlignment = Alignment.Center,
                        ) {
                            when (current) {
                            is VaultDetailState.Loading -> CircularProgressIndicator(
                                color = BrandColors.Accent,
                            )

                            is VaultDetailState.Missing -> Text(
                                text = "This vault item is gone.",
                                style = MaterialTheme.typography.titleMedium,
                                color = BrandColors.OnBackground,
                            )

                            is VaultDetailState.Failed -> Text(
                                text = current.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(24.dp),
                            )

                                else -> Unit
                            }
                        }
                    }
                }

                // overlay header over the top gradient
                AnimatedVisibility(
                    visible = chromeVisible,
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                        ) {
                            CircleIconButton(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                description = "Back",
                                onClick = onBack,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = (state as? VaultDetailState.Ready)?.item?.title
                                        ?: "Vault item",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = BrandColors.OnBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "Secret Vault",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = BrandColors.Muted,
                                )
                            }
                        }
                    }
                }

                val prevId = detailPrevId(
                    com.imgvault.app.ui.gallery.DetailNavList.ids, currentId,
                )
                val nextId = detailNextId(
                    com.imgvault.app.ui.gallery.DetailNavList.ids, currentId,
                )
                val position = detailPositionLabel(
                    com.imgvault.app.ui.gallery.DetailNavList.ids, currentId,
                )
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
                        onClick = { prevId?.let { currentId = it } },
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
                        onClick = { nextId?.let { currentId = it } },
                        modifier = Modifier.padding(end = 16.dp),
                    )
                }

                AnimatedVisibility(
                    visible = chromeVisible && state is VaultDetailState.Ready,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier.align(Alignment.BottomCenter).zIndex(2f),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (position.isNotEmpty()) {
                            Surface(
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                color = Color(0xFF0C0518).copy(alpha = 0.62f),
                                contentColor = Color.White,
                            ) {
                                Text(
                                    text = position,
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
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
                                VaultBarAction(
                                    icon = Icons.Filled.Download,
                                    label = "Download",
                                    onClick = { viewModel.downloadToDevice() },
                                )
                                VaultBarAction(
                                    icon = Icons.Filled.LockOpen,
                                    label = "Restore",
                                    onClick = { showRestore = true },
                                )
                                VaultBarAction(
                                    icon = Icons.Filled.Info,
                                    label = "Info",
                                    onClick = {
                                        scope.launch {
                                            detailScroll.animateScrollTo(
                                                with(density) { viewportHeight.roundToPx() },
                                            )
                                        }
                                    },
                                )
                                VaultBarAction(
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

    if (showRestore) {
        AlertDialog(
            onDismissRequest = { showRestore = false },
            title = { Text("Restore from vault?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "The blob is decrypted and re-uploaded to TeraBox, the plaintext columns come back, and the item returns to the gallery. The vault must be unlocked — a locked vault fails loudly instead of doing nothing.")
                    restoreError?.let { error ->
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
                    // stays open until restored (onBack) so a failure
                    // error is actually seen — closing first made
                    // restore failures silent
                    onClick = { viewModel.restoreFromVault() },
                ) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = { showRestore = false }) { Text("Cancel") }
            },
        )
    }

    if (showDelete) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            title = { Text("Move to trash?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "The item is un-vaulted and moved to Trash — restore puts it back in the vault. The encrypted blob is only deleted on a permanent delete.")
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
                    onClick = { viewModel.deleteItem() },
                ) { Text("Move to trash") }
            },
            dismissButton = {
                TextButton(onClick = { showDelete = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun VaultDetailContent(
    item: VaultItem,
    preview: VaultPreview?,
    video: VaultVideoState?,
    fullImage: ByteArray? = null,
    fullImageError: String? = null,
    download: VaultDetailViewModel.DownloadState =
        VaultDetailViewModel.DownloadState.Idle,
    onDownload: () -> Unit = {},
    viewportHeight: Dp = 600.dp,
    onTapChrome: () -> Unit = {},
    chromeVisible: Boolean = true,
    playerChrome: PlayerChromeState? = null,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(viewportHeight)
                .background(BrandColors.BackgroundDeep),
            contentAlignment = Alignment.Center,
        ) {
            when {
                item.isVideo || item.isAudio ->
                    VaultVideoPane(
                        item = item, preview = preview, video = video,
                        playerChrome = playerChrome,
                    )
                item.isLink -> VaultLinkPane(item = item, preview = preview)
                item.isScene -> Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp),
                ) {
                    VaultPreviewImage(item = item, preview = preview)
                    Text(
                        "3D scene in the vault — download it to view the " +
                            "original, or move it out to open the 3D viewer.",
                        color = BrandColors.OnBackground,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                fullImage != null -> ZoomableBytes(
                    bytes = fullImage,
                    contentDescription = item.title,
                    itemId = item.id,
                    onTapChrome = onTapChrome,
                )
                else -> VaultPreviewImage(
                    item = item, preview = preview, modifier = Modifier.fillMaxSize(),
                )
            }
            // one tap toggles ALL chrome together (1.0.102
            // mockup); only while a direct player is bound
            if (playerChrome?.player != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(item.id) {
                            detectTapGestures(onTap = { onTapChrome() })
                        },
                )
                PlayerTransport(
                    state = playerChrome,
                    visible = chromeVisible,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
        // the info sheet: 16dp rounded top corners over the media,
        // pushed up by the same scroll (Google Photos mediadetails)
        Surface(
            color = BrandColors.Background,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(
                topStart = 16.dp, topEnd = 16.dp,
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(top = 20.dp, bottom = 110.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.fileName.ifBlank { "unnamed file" },
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = listOf(
                        item.mimeType.ifBlank { "unknown type" },
                        formatSize(item.sizeBytes),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                fullImageError?.let { problem ->
                    Text(
                        text = problem,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                when (val dl = download) {
                    is VaultDetailViewModel.DownloadState.Downloading -> Text(
                        text = if (dl.total > 0) {
                            "Downloading decrypted original… " +
                                "${dl.done * 100 / dl.total}%"
                        } else {
                            "Downloading decrypted original…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    is VaultDetailViewModel.DownloadState.Done -> Text(
                        text = "Saved to Downloads/ImgVault/${dl.fileName}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    is VaultDetailViewModel.DownloadState.Failed -> Text(
                        text = "Download failed: ${dl.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Unit
                }
                TextButton(onClick = onDownload) {
                    Icon(Icons.Filled.Download, contentDescription = null)
                    Text(" Download decrypted original")
                }
                item.decryptError?.let { problem ->
                    Text(
                        text = problem,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (item.hosts.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        item.hosts.forEach { host ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = host,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** the decrypted preview still of an item */
@Composable
private fun VaultPreviewImage(item: VaultItem, preview: VaultPreview?, modifier: Modifier = Modifier) {
    when {
        preview == null -> TileFallback(item.title, isVideo = item.isVideo, loading = true)
        preview is VaultPreview.Missing -> TileFallback(item.title, isVideo = item.isVideo)
        preview is VaultPreview.Failed -> Text(
            text = preview.message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(24.dp),
        )
        preview is VaultPreview.Image -> SubcomposeAsyncImage(
            model = preview.bytes,
            contentDescription = item.title,
            contentScale = ContentScale.Fit,
            modifier = modifier.fillMaxSize(),
            loading = { TileFallback(item.title, isVideo = item.isVideo, loading = true) },
            error = { Text("The preview could not be shown.", color = BrandColors.OnBackground) },
        )
    }
}

/**
 * A vault video: the encrypted blob, streamed and decrypted as it plays.
 *
 * The preview still is only the poster while the stream is being picked —
 * a still with a spinner says the video is coming, and a still with no
 * spinner would be a video that never plays. A failure says why instead of
 * leaving the poster up. The player reads through [VaultBlobDataSource],
 * which fetches each chunk's encrypted bytes with a Range request and
 * decrypts them on the fly — the video is never downloaded to a file first.
 */
@Composable
private fun VaultVideoPane(
    item: VaultItem,
    preview: VaultPreview?,
    video: VaultVideoState?,
    playerChrome: PlayerChromeState? = null,
) {
    val context = LocalContext.current
    when (video) {
        null, is VaultVideoState.Loading -> Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            VaultPreviewImage(item = item, preview = preview, modifier = Modifier.fillMaxSize())
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator()
                Text(
                    text = "Loading the video…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = BrandColors.OnBackground,
                )
            }
        }

        is VaultVideoState.Failed -> Text(
            text = video.message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(24.dp),
        )

        is VaultVideoState.Ready -> {
            val exoPlayer = remember(item.id) { ExoPlayer.Builder(context).build() }

            DisposableEffect(exoPlayer) {
                playerChrome?.bind(exoPlayer)
                onDispose {
                    playerChrome?.unbind(exoPlayer)
                    exoPlayer.release()
                }
            }

            LaunchedEffect(video.blobUrl) {
                val factory = ProgressiveMediaSource.Factory(
                    DataSource.Factory {
                        VaultBlobDataSource(ServiceLocator.http, video.blobUrl, video.key)
                    },
                )
                exoPlayer.setMediaSource(
                    factory.createMediaSource(Media3Item.fromUri(video.blobUrl)),
                )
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
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** the size in the unit a human reads */
private fun formatSize(bytes: Long): String {
    if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    if (bytes >= 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    return "$bytes B"
}

/** decrypted full image with pinch zoom + double-tap (parity #27) */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZoomableBytes(
    bytes: ByteArray,
    contentDescription: String,
    itemId: String,
    onTapChrome: () -> Unit = {},
) {
    var scale by remember(itemId) { mutableFloatStateOf(1f) }
    var offset by remember(itemId) { mutableStateOf(Offset.Zero) }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
            val next = (scale * zoomChange).coerceIn(1f, 8f)
        scale = next
        offset = if (next > 1f) offset + panChange else Offset.Zero
    }
    Box(modifier = Modifier.fillMaxSize()) {
        SubcomposeAsyncImage(
            model = bytes,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                // pinch always; pan only while zoomed, so a drag at
                // scale 1 scrolls to the details
                .transformable(transformState, canPan = { scale > 1f })
                .pointerInput(itemId) {
                    detectTapGestures(
                        onTap = { onTapChrome() },
                        onDoubleTap = {
                            if (scale > 1.05f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.5f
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
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            },
            error = {
                Text(
                    "The decrypted full image could not be shown.",
                    color = BrandColors.OnBackground,
                    modifier = Modifier.padding(24.dp),
                )
            },
        )
        if (scale > 1.05f) {
            Surface(
                shape = androidx.compose.foundation.shape.CircleShape,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp),
            ) {
                TextButton(onClick = { scale = 1f; offset = Offset.Zero }) {
                    Text(String.format(Locale.US, "%.1fx", scale))
                }
            }
        }
    }
}

/** a vault link item: decrypted title/URL + open (parity #27) */
@Composable
private fun VaultLinkPane(item: VaultItem, preview: VaultPreview?) {
    val context = LocalContext.current
    var openError by remember(item.id) { mutableStateOf<String?>(null) }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
    ) {
        VaultPreviewImage(item = item, preview = preview)
        Text(
            text = item.pageTitle.ifBlank { item.title },
            style = MaterialTheme.typography.titleMedium,
            color = BrandColors.OnBackground,
        )
        if (item.linkUrl.isNotBlank()) {
            Text(
                text = item.linkUrl,
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.AccentSoft,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(
                onClick = {
                    try {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(item.linkUrl),
                            ),
                        )
                    } catch (error: Exception) {
                        openError = "Could not open the link: " +
                            (error.message ?: error::class.java.simpleName)
                    }
                },
            ) {
                Icon(Icons.Filled.OpenInBrowser, contentDescription = null)
                Text(" Open link")
            }
        } else {
            Text(
                "This link item has no URL in its decrypted metadata.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        openError?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
        }
    }
}


/** one Google-Photos-style bottom-bar action: icon over label */
@Composable
private fun VaultBarAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = BrandColors.OnBackground,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = BrandColors.OnBackground,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
