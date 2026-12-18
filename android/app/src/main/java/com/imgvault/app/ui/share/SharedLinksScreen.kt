package com.imgvault.app.ui.share

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.share.ShareLinkRecord
import com.imgvault.app.ui.common.BrandCard
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.PushedPageHeader
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.ui.gallery.copyToClipboard
import com.imgvault.app.ui.gallery.openExternalUrl
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.launch

/**
 * Manage public share links (parity #36) — the web /links page on
 * Android: every live link for this web user, copy/share/open,
 * revoke with confirm. Revoke is optimistic with restore on
 * failure, like web.
 */
@Composable
fun SharedLinksScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var links by remember { mutableStateOf<List<ShareLinkRecord>>(emptyList()) }
    var revoking by remember { mutableStateOf<ShareLinkRecord?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }

    fun load() {
        loading = true
        error = null
        scope.launch {
            try {
                links = ServiceLocator.shareLinksRepository.listLinks()
            } catch (e: Exception) {
                error = e.message ?: "Shared links could not be loaded."
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { load() }

    BrandPageBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            PushedPageHeader(
                title = "Shared links",
                subtitle = when {
                    loading -> "Loading…"
                    error != null -> "Could not load"
                    else -> "${links.size} live link${if (links.size == 1) "" else "s"} · anyone with a link can view it"
                },
                onBack = onBack,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                actions = {
                    CircleIconButton(
                        icon = Icons.Filled.Refresh,
                        description = "Refresh shared links",
                        onClick = { load() },
                        enabled = !loading,
                    )
                },
            )
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = BrandColors.Accent)
                }
                error != null -> Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "Shared links could not be loaded",
                        style = MaterialTheme.typography.titleMedium,
                        color = BrandColors.OnBackground,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(error.orEmpty(), color = StatusBad, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { load() }) { Text("Retry") }
                }
                links.isEmpty() -> Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Filled.Link,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(44.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "No shared links yet",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = BrandColors.OnBackground,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Create one from an item's menu, a collection, or the gallery view menu. " +
                            "Anyone with the link can view it until you revoke it here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrandColors.Muted,
                    )
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 104.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(links, key = { it.id }) { link ->
                        SharedLinkRow(
                            link = link,
                            busy = busyId == link.id,
                            onCopy = {
                                if (copyToClipboard(context, "ImgVault share link", link.url)) {
                                    Toast.makeText(context, "Share link copied", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(
                                        context,
                                        "Copy failed — the clipboard refused it.",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                            },
                            onShare = {
                                if (!shareText(context, link.title, link.url)) {
                                    Toast.makeText(context, "No app accepted the share.", Toast.LENGTH_LONG).show()
                                }
                            },
                            onOpen = {
                                if (!openExternalUrl(context, link.url)) {
                                    Toast.makeText(context, "No browser accepted the link.", Toast.LENGTH_LONG).show()
                                }
                            },
                            onRevoke = { revoking = link },
                        )
                    }
                }
            }
        }
    }

    revoking?.let { link ->
        AlertDialog(
            onDismissRequest = { revoking = null },
            title = { Text("Revoke this link?") },
            text = {
                Text(
                    "\"${link.title}\" will stop working for everyone who has the URL. " +
                        "Sharing it again later creates a new link.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    revoking = null
                    busyId = link.id
                    val before = links
                    links = links.filter { it.id != link.id }
                    scope.launch {
                        try {
                            ServiceLocator.shareLinksRepository.revokeLink(link.id)
                            Toast.makeText(context, "Share link revoked", Toast.LENGTH_SHORT).show()
                        } catch (e: Exception) {
                            links = before
                            Toast.makeText(
                                context,
                                "Revoke failed: ${e.message ?: e::class.java.simpleName}",
                                Toast.LENGTH_LONG,
                            ).show()
                        } finally {
                            busyId = null
                        }
                    }
                }) { Text("Revoke") }
            },
            dismissButton = {
                TextButton(onClick = { revoking = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SharedLinkRow(
    link: ShareLinkRecord,
    busy: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onOpen: () -> Unit,
    onRevoke: () -> Unit,
) {
    BrandCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val previews = link.previewUrls
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(BrandColors.SurfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (previews.isEmpty()) {
                    Icon(
                        Icons.Filled.Link,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(26.dp),
                    )
                } else if (previews.size == 1) {
                    AsyncImage(
                        model = previews[0],
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Column(Modifier.fillMaxSize()) {
                        Row(Modifier.weight(1f)) {
                            previews.take(2).forEach { url ->
                                AsyncImage(
                                    model = url,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.weight(1f).fillMaxSize(),
                                )
                            }
                        }
                        Row(Modifier.weight(1f)) {
                            previews.drop(2).take(2).forEach { url ->
                                AsyncImage(
                                    model = url,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.weight(1f).fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    link.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    link.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = BrandColors.Muted,
                )
                if (link.updatedAt.isNotBlank()) {
                    Text(
                        "Updated ${link.updatedAt.take(16).replace('T', ' ')}",
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Faint,
                    )
                }
                Row {
                    IconButton(onClick = onCopy, enabled = !busy) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy link", tint = BrandColors.AccentSoft)
                    }
                    IconButton(onClick = onShare, enabled = !busy) {
                        Icon(Icons.Filled.Share, contentDescription = "Share link", tint = BrandColors.AccentSoft)
                    }
                    IconButton(onClick = onOpen, enabled = !busy) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = "Open link", tint = BrandColors.AccentSoft)
                    }
                    IconButton(onClick = onRevoke, enabled = !busy) {
                        Icon(Icons.Filled.Delete, contentDescription = "Revoke link", tint = StatusBad)
                    }
                }
            }
            if (busy) {
                CircularProgressIndicator(
                    color = BrandColors.Accent,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
