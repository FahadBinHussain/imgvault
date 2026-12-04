@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.gallery

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.collections.Collection
import com.imgvault.app.data.model.MediaItem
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
) {
    var reloadKey by remember { mutableIntStateOf(0) }
    var showDelete by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var showMoveToVault by remember { mutableStateOf(false) }
    var moveError by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf(false) }
    var showAssign by remember { mutableStateOf(false) }
    var assignError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val state by produceState<DetailLoadState>(DetailLoadState.Loading, itemId, reloadKey) {
        value = try {
            val item = ServiceLocator.galleryRepository.loadItem(itemId)
            if (item == null) DetailLoadState.Missing else DetailLoadState.Ready(item)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            DetailLoadState.Failed(
                error.message ?: "The item could not be loaded: ${error::class.java.simpleName}",
            )
        }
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

    val title = when (val current = state) {
        is DetailLoadState.Ready -> current.item.title.ifBlank { "Item" }
        else -> "Item"
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    // Move to trash, not a hard delete — the item stays
                    // recoverable until it is deleted forever from Trash.
                    if (state is DetailLoadState.Ready) {
                        IconButton(onClick = { showAssign = true }) {
                            Icon(Icons.Filled.Folder, contentDescription = "Assign to collection")
                        }
                        IconButton(onClick = { showMoveToVault = true }) {
                            Icon(Icons.Filled.Lock, contentDescription = "Move to vault")
                        }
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
                .padding(padding),
        ) {
            when (val current = state) {
                DetailLoadState.Loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }

                DetailLoadState.Missing -> DetailMessage(
                    title = "This item is not in the gallery any more",
                    body = "The row was deleted, or the id does not exist in public.media_items.",
                )

                is DetailLoadState.Failed -> DetailMessage(
                    title = "The item could not be loaded",
                    body = current.message,
                    actionLabel = "Retry",
                    onAction = { reloadKey++ },
                )

                is DetailLoadState.Ready -> {
                    val item = current.item
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        if (item.isVideo) {
                            VideoPane(item = item, provider = hosts.video)
                        } else {
                            ZoomableImage(item = item, provider = hosts.image)
                        }
                    }
                    ItemInfo(
                        item = item,
                        hosts = hosts,
                        collectionName = collections.find { it.id == item.collectionId }?.name,
                        onAssign = { showAssign = true },
                    )
                }
            }
        }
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
                        ServiceLocator.collectionsRepository.assignToCollection(itemId, collectionId)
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

    if (showMoveToVault) {
        AlertDialog(
            onDismissRequest = { if (!moving) showMoveToVault = false },
            title = { Text("Move to vault?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "The file is encrypted and uploaded as a vault blob, the plaintext columns are blanked, and the item leaves the gallery. The vault must be unlocked — a locked vault fails loudly instead of doing nothing.")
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
                        scope.launch {
                            moving = true
                            moveError = null
                            try {
                                ServiceLocator.vaultMoveRunner.moveToVault(itemId)
                                showMoveToVault = false
                                onBack()
                            } catch (e: Exception) {
                                moveError = e.message ?: "Move to vault failed."
                            } finally {
                                moving = false
                            }
                        }
                    },
                ) { Text("Move to vault") }
            },
            dismissButton = {
                TextButton(enabled = !moving, onClick = { showMoveToVault = false }) { Text("Cancel") }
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
                                val moved = ServiceLocator.galleryRepository.moveToTrash(itemId)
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

@Composable
private fun ZoomableImage(
    item: MediaItem,
    provider: String,
    modifier: Modifier = Modifier,
) {
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }

    val url = item.displayImage(provider)?.url.orEmpty()
    if (url.isEmpty()) {
        DetailMessage(
            title = "This image has no image host link",
            body = "No image host link exists for this item — neither ImgBB nor Pixvid has it. " +
                "Open it from the extension.",
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier.fillMaxSize()) {
            AsyncImage(
                model = url,
                contentDescription = item.title,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(item.id) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val next = (scale * zoom).coerceIn(1f, MAX_SCALE)
                            scale = next
                            offset = if (next > 1f) offset + pan else Offset.Zero
                        }
                    }
                    .pointerInput(item.id) {
                        detectTapGestures(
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

@Composable
private fun VideoPane(
    item: MediaItem,
    provider: String,
    modifier: Modifier = Modifier,
) {
    val link = item.displayVideo(provider)
    val storedUrl = link?.url.orEmpty()
    val context = LocalContext.current
    // A stored TeraBox dlink expires in 8h, so mint a fresh one on open.
    // Without this the player (or the WebView) gets error 31360
    // "expire time out error" from the stale link.
    val fsId = item.teraboxFsId
    val freshDlink by produceState<String?>(initialValue = null, fsId, item.title) {
        value = if (fsId.isNotEmpty()) {
            runCatching {
                ServiceLocator.teraBoxClient.resolveDlink(fsId, item.title)
            }.getOrNull()
        } else {
            null
        }
    }
    val url = freshDlink ?: storedUrl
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
                onDispose { exoPlayer.release() }
            }

            LaunchedEffect(url) {
                exoPlayer.setMediaItem(Media3Item.fromUri(url))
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
                modifier = modifier.fillMaxSize(),
            )
        }

        // a host that serves a PAGE plays in an in-app WebView instead of
        // the external browser: the page IS the player, and the WebView
        // carries the TeraBox session cookie so it loads logged-in.
        else -> WebVideoPane(url = url, modifier = modifier)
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
)

@Composable
private fun ItemInfo(
    item: MediaItem,
    hosts: HostDefaults,
    collectionName: String?,
    onAssign: () -> Unit,
) {
    val servingHost = if (item.isVideo) {
        item.displayVideo(hosts.video)?.sourceKey
    } else {
        item.displayImage(hosts.image)?.sourceKey
    }
    val availableHosts = if (item.isVideo) item.videoHosts.keys else item.imageHosts.keys

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = item.title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        if (item.description.isNotBlank()) {
            Text(
                text = item.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Collection: ${collectionName ?: "none"}",
                style = MaterialTheme.typography.labelMedium,
            )
            TextButton(onClick = onAssign) {
                Text(if (item.collectionId != null) "Change collection" else "Add to collection")
            }
        }
        Text(
            text = "Served by: ${servingHost ?: "no host"}",
            style = MaterialTheme.typography.labelMedium,
        )
        if (availableHosts.isNotEmpty()) {
            Text(
                text = "Hosts with a link: ${availableHosts.joinToString(", ")}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
