@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.vault

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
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
import com.imgvault.app.ui.grid.TileFallback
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

    LaunchedEffect(currentId) { viewModel.load(currentId) }
    LaunchedEffect(deleted) { if (deleted) onBack() }
    LaunchedEffect(restored) { if (restored) onBack() }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    val title = (state as? VaultDetailState.Ready)?.item?.title ?: "Vault item"
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (state is VaultDetailState.Ready) {
                        IconButton(onClick = { viewModel.downloadToDevice() }) {
                            Icon(Icons.Filled.Download, contentDescription = "Download to device")
                        }
                        IconButton(onClick = { showRestore = true }) {
                            Icon(Icons.Filled.LockOpen, contentDescription = "Restore from vault")
                        }
                        // Un-vault + move to trash — the item stays recoverable
                        // until it is deleted forever from Trash.
                        IconButton(onClick = { showDelete = true }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Move to trash")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color(0xFF101010)),
        ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            when (val current = state) {
                is VaultDetailState.Loading -> CircularProgressIndicator()

                is VaultDetailState.Missing -> Text(
                    text = "This vault item is gone.",
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                )

                is VaultDetailState.Failed -> Text(
                    text = current.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(24.dp),
                )

                is VaultDetailState.Ready -> VaultDetailContent(
                    current.item, current.preview, video,
                    fullImage = fullImage,
                    fullImageError = fullImageError,
                    download = download,
                    onDownload = viewModel::downloadToDevice,
                )
            }
        }
        com.imgvault.app.ui.gallery.DetailNavRow(
            ids = com.imgvault.app.ui.gallery.DetailNavList.ids,
            currentId = currentId,
            onNavigate = { currentId = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp),
        )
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
                    onClick = {
                        showRestore = false
                        viewModel.restoreFromVault()
                    },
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
                    onClick = {
                        showDelete = false
                        viewModel.deleteItem()
                    },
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
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            when {
                item.isVideo || item.isAudio ->
                    VaultVideoPane(item = item, preview = preview, video = video)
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
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                fullImage != null -> ZoomableBytes(
                    bytes = fullImage,
                    contentDescription = item.title,
                    itemId = item.id,
                )
                else -> VaultPreviewImage(
                    item = item, preview = preview, modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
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
            error = { Text("The preview could not be shown.", color = Color.White) },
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
private fun VaultVideoPane(item: VaultItem, preview: VaultPreview?, video: VaultVideoState?) {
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
                    color = Color.White,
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
                onDispose { exoPlayer.release() }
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
                        useController = true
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
@Composable
private fun ZoomableBytes(bytes: ByteArray, contentDescription: String, itemId: String) {
    var scale by remember(itemId) { mutableFloatStateOf(1f) }
    var offset by remember(itemId) { mutableStateOf(Offset.Zero) }
    Box(modifier = Modifier.fillMaxSize()) {
        SubcomposeAsyncImage(
            model = bytes,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(itemId) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val next = (scale * zoom).coerceIn(1f, 8f)
                        scale = next
                        offset = if (next > 1f) offset + pan else Offset.Zero
                    }
                }
                .pointerInput(itemId) {
                    detectTapGestures(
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
                    color = Color.White,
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
            color = Color.White,
        )
        if (item.linkUrl.isNotBlank()) {
            Text(
                text = item.linkUrl,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFB9A8E8),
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
