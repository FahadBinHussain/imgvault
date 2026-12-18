@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.vault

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultPreview
import com.imgvault.app.ui.common.BrandPageBackground
import com.imgvault.app.ui.common.CircleIconButton
import com.imgvault.app.ui.common.TabPageHeader
import com.imgvault.app.ui.grid.JustifiedGrid
import com.imgvault.app.ui.grid.TileFallback
import com.imgvault.app.ui.grid.VideoBadge
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.launch

/**
 * The vault screen — the approved mockup (1.0.67).
 *
 * Locked: a calm full-password entry (letters, symbols, everything —
 * his correction Dec 18, NOT a numeric PIN): lock tile, "Secret
 * Vault", the REAL row count, password field with show/hide, Unlock.
 * Unlocked: the gallery grid (the shared one in `ui/grid`, original
 * aspect, counted date headers) under a Secret Vault header with a
 * lock action, search and kind chips with real counts.
 *
 * The unlock/move logic is untouched — this is UI only. The count
 * decrypts nothing; it counts rows.
 */
@Composable
fun VaultScreen(
    onBack: () -> Unit,
    onOpenItem: (VaultItem) -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: VaultViewModel = viewModel(),
) {
    val locked by viewModel.locked.collectAsStateWithLifecycle()
    val items by viewModel.items.collectAsStateWithLifecycle()
    val itemCount by viewModel.itemCount.collectAsStateWithLifecycle()
    val previews by viewModel.previews.collectAsStateWithLifecycle()
    val unlocking by viewModel.unlocking.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    // the one persisted pinch density, shared with the gallery (#21)
    val appSettings by com.imgvault.app.core.ServiceLocator.settings.settings
        .collectAsStateWithLifecycle(
            initialValue = com.imgvault.app.core.settings.AppSettings(),
        )
    var gridDensity by remember { mutableStateOf(appSettings.gridDensity) }
    LaunchedEffect(appSettings.gridDensity) { gridDensity = appSettings.gridDensity }
    val densityScope = androidx.compose.runtime.rememberCoroutineScope()

    var passcode by rememberSaveable { mutableStateOf("") }

    BrandPageBackground(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            if (locked) {
                LockedPane(
                    passcode = passcode,
                    onPasscodeChange = { passcode = it },
                    itemCount = itemCount,
                    unlocking = unlocking,
                    onUnlock = { viewModel.unlock(passcode) },
                    error = error,
                )
            } else {
                UnlockedPane(
                    items = items,
                    previews = previews,
                    error = error,
                    refreshing = refreshing,
                    onRefresh = viewModel::refresh,
                    density = gridDensity,
                    onDensityChange = { density ->
                        val columnsChanged =
                            com.imgvault.app.core.settings.AppSettings.gridColumnsFor(density) !=
                                com.imgvault.app.core.settings.AppSettings.gridColumnsFor(gridDensity)
                        gridDensity = density
                        if (columnsChanged) {
                            densityScope.launch {
                                com.imgvault.app.core.ServiceLocator.settings
                                    .setGridDensity(density)
                            }
                        }
                    },
                    onLock = viewModel::lock,
                    onRequestPreview = viewModel::requestPreview,
                    onOpenItem = onOpenItem,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun LockedPane(
    passcode: String,
    onPasscodeChange: (String) -> Unit,
    itemCount: Int?,
    unlocking: Boolean,
    onUnlock: () -> Unit,
    error: String?,
) {
    var showPassword by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(72.dp))
        // the lock tile
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = BrandColors.DeepPurple.copy(alpha = 0.55f),
            modifier = Modifier
                .size(96.dp)
                .border(1.dp, BrandColors.Accent.copy(alpha = 0.35f), RoundedCornerShape(28.dp)),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Filled.Lock,
                    contentDescription = null,
                    tint = Color(0xFFE9DEFC),
                    modifier = Modifier.size(40.dp),
                )
            }
        }
        Spacer(Modifier.height(22.dp))
        Text(
            text = "Secret Vault",
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = BrandColors.OnBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (itemCount != null) {
                "$itemCount items · encrypted on this device"
            } else {
                "Encrypted on this device"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Muted,
            textAlign = TextAlign.Center,
        )
        Text(
            text = "Enter your password to unlock",
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(30.dp))
        Text(
            text = "VAULT PASSWORD",
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.1.sp,
            color = BrandColors.AccentSoft,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 8.dp),
        )
        OutlinedTextField(
            value = passcode,
            onValueChange = onPasscodeChange,
            singleLine = true,
            placeholder = { Text("Vault password", color = BrandColors.Faint) },
            visualTransformation = if (showPassword) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { if (!unlocking && passcode.isNotBlank()) onUnlock() },
            ),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (showPassword) "Hide password" else "Show password",
                        tint = BrandColors.Muted,
                    )
                }
            },
            shape = RoundedCornerShape(18.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BrandColors.Accent,
                unfocusedBorderColor = Color.White.copy(alpha = 0.14f),
                focusedContainerColor = Color.White.copy(alpha = 0.05f),
                unfocusedContainerColor = Color.White.copy(alpha = 0.05f),
                focusedTextColor = BrandColors.OnBackground,
                unfocusedTextColor = BrandColors.OnBackground,
                cursorColor = BrandColors.AccentSoft,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onUnlock,
            enabled = !unlocking && passcode.isNotBlank(),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF7C3AED),
                contentColor = Color.White,
                disabledContainerColor = Color(0xFF7C3AED).copy(alpha = 0.4f),
                disabledContentColor = Color.White.copy(alpha = 0.6f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
        ) {
            if (unlocking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = Color.White,
                )
                Text("Unlocking…", modifier = Modifier.padding(start = 8.dp))
            } else {
                Text("Unlock", style = MaterialTheme.typography.titleMedium)
            }
        }
        error?.let { message ->
            Spacer(Modifier.height(14.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private enum class VaultKindFilter(val label: String) {
    ALL("All"),
    VIDEOS("Videos"),
    IMAGES("Images"),
    LINKS("Links"),
}

private fun VaultItem.matchesKind(filter: VaultKindFilter): Boolean = when (filter) {
    VaultKindFilter.ALL -> true
    VaultKindFilter.VIDEOS -> isVideo
    VaultKindFilter.IMAGES -> !isVideo && raw.mediaKind == "image"
    VaultKindFilter.LINKS -> raw.mediaKind == "link"
}

@Composable
private fun UnlockedPane(
    items: List<VaultItem>,
    previews: Map<String, VaultPreview>,
    error: String?,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    density: Float,
    onDensityChange: (Float) -> Unit,
    onLock: () -> Unit,
    onRequestPreview: (String) -> Unit,
    onOpenItem: (VaultItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by remember { mutableStateOf(VaultKindFilter.ALL) }
    // exact-tag scope (parity #22) — screen-local like the kind
    // filter, so locking the vault drops it with the decrypted list
    var tagFilter by remember { mutableStateOf<String?>(null) }
    val tagCounts = com.imgvault.app.ui.gallery.GalleryFilter
        .tagCountsOf(items.map { it.tags })
    val visible = items.filter { item ->
        item.matchesKind(filter) &&
            (tagFilter == null ||
                item.tags.any { it.trim().equals(tagFilter, ignoreCase = true) }) &&
            (query.isBlank() ||
                item.title.contains(query.trim(), ignoreCase = true) ||
                item.tags.any { it.contains(query.trim(), ignoreCase = true) })
    }

    Column(modifier = modifier) {
        TabPageHeader(
            title = "Secret Vault",
            subtitle = "${items.size} items · encrypted",
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
            actions = {
                CircleIconButton(
                    icon = Icons.Filled.Lock,
                    description = "Lock vault",
                    onClick = onLock,
                )
            },
        )
        // search pill
        Surface(
            shape = RoundedCornerShape(25.dp),
            color = Color.White.copy(alpha = 0.06f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .border(1.dp, Color.White.copy(alpha = 0.09f), RoundedCornerShape(25.dp)),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = null,
                    tint = BrandColors.AccentSoft,
                    modifier = Modifier.size(20.dp),
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text("Search the vault…", color = BrandColors.Faint) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedTextColor = BrandColors.OnBackground,
                        unfocusedTextColor = BrandColors.OnBackground,
                        cursorColor = BrandColors.AccentSoft,
                    ),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        // kind chips with real counts
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 2.dp),
        ) {
            VaultKindFilter.entries.forEach { entry ->
                val count = items.count { it.matchesKind(entry) }
                VaultChip(
                    label = entry.label,
                    count = count,
                    selected = filter == entry,
                    onClick = { filter = entry },
                )
            }
        }
        // tag chips (parity #22): the decrypted tags that actually
        // exist, with counts; tap scopes, tap again clears. An
        // unreadable item carries no tags and never matches a scope.
        if (tagCounts.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 6.dp),
            ) {
                tagCounts.forEach { tagCount ->
                    val selected = tagFilter?.equals(tagCount.tag, ignoreCase = true) == true
                    VaultChip(
                        label = "#${tagCount.tag}",
                        count = tagCount.count,
                        selected = selected,
                        onClick = {
                            tagFilter = if (selected) null else tagCount.tag
                        },
                    )
                }
            }
        }
        if (tagFilter != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "Viewing tag: $tagFilter",
                    style = MaterialTheme.typography.labelLarge,
                    color = BrandColors.OnBackground,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                androidx.compose.material3.TextButton(onClick = { tagFilter = null }) {
                    Text("Show all")
                }
            }
        }
        error?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }
        // pull-to-refresh (parity #20): re-reads the vault rows; a
        // failure lands in the error line above, items stay.
        androidx.compose.material3.pulltorefresh.PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = onRefresh,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            if (visible.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (items.isEmpty()) {
                            "The vault is empty"
                        } else {
                            "Nothing in the vault matches"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = BrandColors.Muted,
                    )
                }
            } else {
                JustifiedGrid(
                    items = visible,
                    ratioOf = { it.aspectRatio },
                    dayKeyOf = { it.dayKey },
                    bottomPaddingDp = 104f,
                    density = density,
                    onDensityChange = onDensityChange,
                ) { item, widthDp, heightDp ->
                    VaultTile(
                        item = item,
                        preview = previews[item.id],
                        widthDp = widthDp,
                        heightDp = heightDp,
                        onRequestPreview = onRequestPreview,
                        // prev/next walks the visible (searched /
                        // kind-filtered) vault list (parity #33)
                        onOpen = {
                            com.imgvault.app.ui.gallery.DetailNavList
                                .set(visible.map { it.id })
                            onOpenItem(item)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun VaultChip(label: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) BrandColors.ChipSelected else Color.White.copy(alpha = 0.055f),
        modifier = Modifier
            .border(
                1.dp,
                if (selected) BrandColors.ChipSelected else Color.White.copy(alpha = 0.09f),
                RoundedCornerShape(20.dp),
            )
            .clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) BrandColors.ChipSelectedText else Color(0xFFD9CDF2),
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) BrandColors.ChipSelectedCount else Color(0xFF9D86C9),
            )
        }
    }
}

/**
 * One vault tile: the picture the app decrypted itself.
 *
 * An item that cannot be read keeps its place and says so — the grid never
 * pretends a broken item is an empty one.
 */
@Composable
private fun VaultTile(
    item: VaultItem,
    preview: VaultPreview?,
    widthDp: Float,
    heightDp: Float,
    onRequestPreview: (String) -> Unit,
    onOpen: () -> Unit,
) {
    LaunchedEffect(item.id) { onRequestPreview(item.id) }
    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .height(heightDp.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable { onOpen() },
    ) {
        when {
            item.decryptError != null -> VaultTileError(item.decryptError)
            preview == null -> TileFallback(item.title, isVideo = item.isVideo, loading = true)
            preview is VaultPreview.Missing -> TileFallback(item.title, isVideo = item.isVideo)
            preview is VaultPreview.Failed -> VaultTileError(preview.message)
            preview is VaultPreview.Image -> SubcomposeAsyncImage(
                model = preview.bytes,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = { TileFallback(item.title, isVideo = item.isVideo, loading = true) },
                error = { VaultTileError("The preview could not be shown.") },
            )
        }
        if (item.isVideo) {
            VideoBadge(
                duration = item.durationLabel,
                withPlayIcon = preview is VaultPreview.Image,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp),
            )
        }
    }
}

/** what a tile says when the item could not be read */
@Composable
private fun VaultTileError(message: String) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.errorContainer)
            .padding(6.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onErrorContainer,
        )
        Text(
            text = message,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onErrorContainer,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
