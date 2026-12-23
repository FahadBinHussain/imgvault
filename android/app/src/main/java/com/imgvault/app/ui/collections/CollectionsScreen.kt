package com.imgvault.app.ui.collections

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.collections.Collection
import com.imgvault.app.data.share.CreatedShareLink
import com.imgvault.app.ui.share.ShareLinkDialog
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.PushedPageHeader
import com.imgvault.app.ui.common.StatusBad
import com.imgvault.app.ui.theme.BrandColors

/**
 * The collections page — the approved mockup (1.0.67): two-column
 * cards, a cover collage of up to three REAL item thumbs (one big,
 * two stacked), name + real count, and a dashed New collection card
 * as the create affordance. Rename/delete live on each card's
 * overflow — the CRUD itself is untouched.
 */
@Composable
fun CollectionsScreen(
    onBack: () -> Unit,
    onOpenCollection: (Collection) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: CollectionsViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()

    var showCreate by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<Collection?>(null) }
    var deleting by remember { mutableStateOf<Collection?>(null) }
    var shareBusyId by remember { mutableStateOf<String?>(null) }
    var createdShareLink by remember { mutableStateOf<CreatedShareLink?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) { viewModel.load() }

    val ready = state as? CollectionsUiState.Ready
    val totalItems = ready?.collections?.sumOf { it.imageCount } ?: 0

    BrandPageBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            PushedPageHeader(
                title = "Collections",
                subtitle = if (ready == null) {
                    ""
                } else {
                    "${ready.collections.size} collection" +
                        "${if (ready.collections.size == 1) "" else "s"} · $totalItems items"
                },
                onBack = onBack,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                actions = {
                    CircleIconButton(
                        icon = Icons.Filled.Add,
                        description = "New collection",
                        onClick = { showCreate = true },
                        enabled = !busy,
                    )
                },
            )
            when (val current = state) {
                CollectionsUiState.Loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = BrandColors.Accent)
                }

                is CollectionsUiState.Failed -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "The collections could not be loaded",
                        style = MaterialTheme.typography.titleMedium,
                        color = BrandColors.OnBackground,
                    )
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = StatusBad,
                    )
                    Button(onClick = viewModel::load) { Text("Retry") }
                }

                is CollectionsUiState.Ready -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        contentPadding = PaddingValues(
                            start = 20.dp,
                            end = 20.dp,
                            top = 10.dp,
                            bottom = 28.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (current.notice != null) {
                            item(span = { GridItemSpan(2) }) {
                                Text(
                                    text = current.notice,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = BrandColors.Muted,
                                )
                            }
                        }
                        items(current.collections, key = { it.id }) { collection ->
                            CollectionCard(
                                collection = collection,
                                covers = current.covers[collection.id].orEmpty(),
                                busy = busy,
                                onOpen = { onOpenCollection(collection) },
                                onRename = { renaming = collection },
                                onDelete = { deleting = collection },
                                onShare = {
                                    if (shareBusyId == null) {
                                        shareBusyId = collection.id
                                        scope.launch {
                                            try {
                                                createdShareLink = ServiceLocator
                                                    .shareLinksRepository
                                                    .createCollectionLink(collection.id, collection.name)
                                            } catch (e: Exception) {
                                                android.widget.Toast.makeText(
                                                    context,
                                                    "Share link failed: ${e.message ?: e::class.java.simpleName}",
                                                    android.widget.Toast.LENGTH_LONG,
                                                ).show()
                                            } finally {
                                                shareBusyId = null
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        item(key = "new-collection") {
                            NewCollectionCard(
                                enabled = !busy,
                                onClick = { showCreate = true },
                            )
                        }
                    }
                }
            }
        }
    }

    createdShareLink?.let { link ->
        ShareLinkDialog(link = link, onDismiss = { createdShareLink = null })
    }

    if (showCreate) {
        CollectionNameDialog(
            title = "New collection",
            onDismiss = { showCreate = false },
            onSave = { name, description ->
                showCreate = false
                viewModel.create(name, description)
            },
        )
    }

    renaming?.let { collection ->
        CollectionNameDialog(
            title = "Rename collection",
            initialName = collection.name,
            initialDescription = collection.description,
            onDismiss = { renaming = null },
            onSave = { name, _ ->
                renaming = null
                viewModel.rename(collection.id, name)
            },
        )
    }

    deleting?.let { collection ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete \"${collection.name}\"?") },
            text = {
                Text(
                    "The ${collection.imageCount} item${if (collection.imageCount == 1) "" else "s"} in it stay in the gallery — they just lose the assignment.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    viewModel.delete(collection.id, collection.name)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun CollectionCard(
    collection: Collection,
    covers: List<String>,
    busy: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onShare: () -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.05f),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(20.dp))
            .clickable(onClick = onOpen),
    ) {
        Column {
            CoverCollage(covers = covers)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = collection.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = BrandColors.OnBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${collection.imageCount} item" +
                            if (collection.imageCount == 1) "" else "s",
                        style = MaterialTheme.typography.bodySmall,
                        color = BrandColors.Muted,
                    )
                    if (collection.description.isNotBlank()) {
                        Text(
                            text = collection.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = BrandColors.Faint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box {
                    Surface(
                        shape = CircleShape,
                        color = Color.Transparent,
                        modifier = Modifier
                            .size(34.dp)
                            .clickable(enabled = !busy) { menuOpen = true },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = "More for ${collection.name}",
                                tint = BrandColors.Muted,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Share album") },
                            leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onShare()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete") },
                            leadingIcon = { Icon(Icons.Filled.Delete, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * The cover: one big thumb left, two stacked right — real item
 * thumbs only. Fewer thumbs = bigger tiles; none = the folder mark
 * on the brand surface, never a fake picture.
 */
@Composable
private fun CoverCollage(covers: List<String>) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1.25f)
            .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
            .background(BrandColors.SurfaceVariant),
    ) {
        when {
            covers.isEmpty() -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Folder,
                    contentDescription = null,
                    tint = BrandColors.AccentSoft,
                    modifier = Modifier.size(36.dp),
                )
            }
            covers.size == 1 -> AsyncImage(
                model = covers[0],
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            else -> Row(modifier = Modifier.fillMaxSize()) {
                AsyncImage(
                    model = covers[0],
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .weight(2f)
                        .fillMaxHeight(),
                )
                Spacer(Modifier.size(2.dp))
                Column(modifier = Modifier.weight(1f)) {
                    AsyncImage(
                        model = covers[1],
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                    if (covers.size > 2) {
                        Spacer(Modifier.height(2.dp))
                        AsyncImage(
                            model = covers[2],
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NewCollectionCard(enabled: Boolean, onClick: () -> Unit) {
    val dashColor = BrandColors.Accent.copy(alpha = 0.55f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.82f)
            .clip(RoundedCornerShape(20.dp))
            .background(BrandColors.OnBackground.copy(alpha = 0.03f))
            .drawBehind {
                drawRoundRect(
                    color = dashColor,
                    cornerRadius = CornerRadius(20.dp.toPx()),
                    style = Stroke(
                        width = 1.5.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                    ),
                )
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(
                shape = CircleShape,
                color = BrandColors.SurfaceVariant,
                modifier = Modifier.size(52.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = "New collection",
                style = MaterialTheme.typography.titleSmall,
                color = BrandColors.OnBackground,
            )
        }
    }
}

@Composable
private fun CollectionNameDialog(
    title: String,
    initialName: String = "",
    initialDescription: String = "",
    onDismiss: () -> Unit,
    onSave: (name: String, description: String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; error = null },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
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
                if (name.isBlank()) {
                    error = "Collection name is required"
                    return@TextButton
                }
                onSave(name, description)
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
