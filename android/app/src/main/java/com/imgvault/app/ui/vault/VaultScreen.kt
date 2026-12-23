@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.vault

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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import com.imgvault.app.ui.common.BulkProgressDialog
import com.imgvault.app.ui.common.ViewModeToggle
import com.imgvault.app.ui.grid.JustifiedGrid
import com.imgvault.app.ui.grid.ListFeed
import com.imgvault.app.ui.grid.buildGrid
import com.imgvault.app.ui.grid.buildListEntries
import com.imgvault.app.ui.grid.entryIndexOfKey
import com.imgvault.app.ui.grid.TileFallback
import com.imgvault.app.ui.grid.VideoBadge
import com.imgvault.app.ui.theme.BrandColors
import kotlinx.coroutines.launch

/**
 * The vault screen — the approved mockup (1.0.67).
 *
 * Locked: a calm full-password entry (letters, symbols, everything —
 * his correction Dec 18, NOT a numeric PIN): lock tile, "Secret
 * Vault", password field with show/hide, Unlock. NO item count while
 * locked (his order Dec 23 — the count itself is a security leak);
 * the count shows only in the unlocked header.
 * Unlocked: the gallery grid (the shared one in `ui/grid`, original
 * aspect, counted date headers) under a Secret Vault header with a
 * lock action, search and kind chips with real counts.
 *
 * The unlock/move logic is untouched — this is UI only.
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
    val previews by viewModel.previews.collectAsStateWithLifecycle()
    val unlocking by viewModel.unlocking.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val configExists by viewModel.configExists.collectAsStateWithLifecycle()
    val working by viewModel.working.collectAsStateWithLifecycle()
    val bulkProgress by viewModel.bulkProgress.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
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
            if (locked && configExists == false) {
                CreateVaultPane(
                    working = working,
                    error = error,
                    onCreate = viewModel::createVault,
                )
            } else if (locked) {
                LockedPane(
                    passcode = passcode,
                    onPasscodeChange = { passcode = it },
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
                    working = working,
                    notice = notice,
                    onClearNotice = viewModel::clearNotice,
                    onChangePasscode = viewModel::changePasscode,
                    onBulkAction = viewModel::bulkAction,
                    bulkProgress = bulkProgress,
                    onBulkDownload = viewModel::bulkDownload,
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
                    tint = BrandColors.OnBackground,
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
            // never the count here — locked means nothing about
            // the contents shows, not even how many (Dec 23)
            text = VAULT_LOCKED_SUBTITLE,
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
                unfocusedBorderColor = BrandColors.OnBackground.copy(alpha = 0.14f),
                focusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                unfocusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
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
                containerColor = BrandColors.Accent,
                contentColor = BrandColors.OnAccent,
                disabledContainerColor = BrandColors.Accent.copy(alpha = 0.4f),
                disabledContentColor = BrandColors.OnAccent.copy(alpha = 0.6f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
        ) {
            if (unlocking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = BrandColors.OnAccent,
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
    working: Boolean = false,
    notice: String? = null,
    onClearNotice: () -> Unit = {},
    onChangePasscode: (String, String, String) -> Unit = { _, _, _ -> },
    onBulkAction: (Set<String>, Boolean, () -> Unit) -> Unit = { _, _, _ -> },
    bulkProgress: com.imgvault.app.data.bulk.BulkProgress? = null,
    onBulkDownload: (Set<String>, () -> Unit) -> Unit = { _, _ -> },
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
    // sort (parity #26): the gallery's persisted order, same menu
    val appSettings by com.imgvault.app.core.ServiceLocator.settings.settings
        .collectAsStateWithLifecycle(
            initialValue = com.imgvault.app.core.settings.AppSettings(),
        )
    var sortOrder by remember { mutableStateOf(appSettings.sortOrder) }
    LaunchedEffect(appSettings.sortOrder) { sortOrder = appSettings.sortOrder }
    var feedLayout by remember { mutableStateOf(appSettings.feedLayout) }
    LaunchedEffect(appSettings.feedLayout) { feedLayout = appSettings.feedLayout }
    val sortScope = androidx.compose.runtime.rememberCoroutineScope()
    var sortMenuOpen by remember { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }
    var showChangePasscode by remember { mutableStateOf(false) }
    // select mode (parity #26): long-press or Select, bulk move-out/trash
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmBulkTrash by remember { mutableStateOf(false) }
    fun exitSelection() {
        selectionMode = false
        selectedIds = emptySet()
    }
    val visible = filterVaultItems(items, query, filter, tagFilter, sortOrder)

    Column(modifier = modifier) {
        TabPageHeader(
            title = "Secret Vault",
            subtitle = "${items.size} items · encrypted",
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
            actions = {
                Box {
                    CircleIconButton(
                        icon = Icons.Filled.MoreVert,
                        description = "Vault options",
                        onClick = { overflowOpen = true },
                    )
                    DropdownMenu(
                        expanded = overflowOpen,
                        onDismissRequest = { overflowOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("Change vault password") },
                            onClick = {
                                overflowOpen = false
                                showChangePasscode = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(if (selectionMode) "Done selecting" else "Select items") },
                            onClick = {
                                overflowOpen = false
                                if (selectionMode) exitSelection() else selectionMode = true
                            },
                        )
                    }
                }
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
            color = BrandColors.OnBackground.copy(alpha = 0.06f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(25.dp)),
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
                val count = items.filter { it.matchesVaultQuery(query) }.count { it.matchesVaultKind(entry) }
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
        notice?.let { message ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = BrandColors.AccentSoft,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClearNotice) {
                    Icon(Icons.Filled.Close, contentDescription = "Dismiss", tint = BrandColors.Muted)
                }
            }
        }
        // sort row (parity #26) — gallery orders + labels
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 2.dp),
        ) {
            Box {
                androidx.compose.material3.TextButton(onClick = { sortMenuOpen = true }) {
                    Text(
                        "Sort: " + com.imgvault.app.core.settings.AppSettings.sortLabel(sortOrder),
                        color = BrandColors.AccentSoft,
                    )
                }
                DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                    com.imgvault.app.core.settings.AppSettings.SORT_ORDERS.forEach { order ->
                        DropdownMenuItem(
                            text = {
                                Text(com.imgvault.app.core.settings.AppSettings.sortLabel(order))
                            },
                            onClick = {
                                sortMenuOpen = false
                                sortOrder = order
                                sortScope.launch {
                                    com.imgvault.app.core.ServiceLocator.settings
                                        .setSortOrder(order)
                                }
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            ViewModeToggle(
                layout = feedLayout,
                onLayoutChange = { layout ->
                    feedLayout = layout
                    sortScope.launch {
                        com.imgvault.app.core.ServiceLocator.settings
                            .setFeedLayout(layout)
                    }
                },
            )
            if (selectionMode) {
                Spacer(Modifier.width(10.dp))
                Text(
                    "${selectedIds.size} selected",
                    style = MaterialTheme.typography.labelLarge,
                    color = BrandColors.OnBackground,
                )
            }
        }
        if (selectionMode) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 4.dp),
            ) {
                Button(
                    onClick = {
                        onBulkDownload(selectedIds) { exitSelection() }
                    },
                    enabled = selectedIds.isNotEmpty() && !working,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (working) "Working…" else "Download")
                }
                Button(
                    onClick = {
                        onBulkAction(selectedIds, true) { exitSelection() }
                    },
                    enabled = selectedIds.isNotEmpty() && !working,
                    modifier = Modifier.weight(1f),
                ) { Text(if (working) "Working…" else "Move out") }
                Button(
                    onClick = { confirmBulkTrash = true },
                    enabled = selectedIds.isNotEmpty() && !working,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("Trash") }
                androidx.compose.material3.TextButton(onClick = { exitSelection() }) {
                    Text("Done")
                }
            }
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
                VaultFeed(
                    visible = visible,
                    previews = previews,
                    density = density,
                    onDensityChange = onDensityChange,
                    layout = feedLayout,
                    sortOrder = sortOrder,
                    selectionMode = selectionMode,
                    selectedIds = selectedIds,
                    onRequestPreview = onRequestPreview,
                    onLongPress = { item ->
                        selectionMode = true
                        selectedIds = selectedIds + item.id
                    },
                    onOpen = { item ->
                        if (selectionMode) {
                            selectedIds = toggleVaultSelection(selectedIds, item.id)
                        } else {
                            com.imgvault.app.ui.gallery.DetailNavList
                                .set(visible.map { it.id })
                            onOpenItem(item)
                        }
                    },
                )
            }
        }
    }

    bulkProgress?.let { progress ->
        BulkProgressDialog(title = "Downloading", progress = progress)
    }
    if (showChangePasscode) {
        ChangePasscodeDialog(
            working = working,
            onDismiss = { showChangePasscode = false },
            onConfirm = { current, new, confirm ->
                showChangePasscode = false
                onChangePasscode(current, new, confirm)
            },
        )
    }
    if (confirmBulkTrash) {
        AlertDialog(
            onDismissRequest = { confirmBulkTrash = false },
            title = { Text("Move ${selectedIds.size} items to trash?") },
            text = {
                Text(
                    "They stay in Trash until deleted forever — restore " +
                        "puts them back in the vault.",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        confirmBulkTrash = false
                        onBulkAction(selectedIds, false) { exitSelection() }
                    },
                ) { Text("Move to trash") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(
                    onClick = { confirmBulkTrash = false },
                ) { Text("Cancel") }
            },
        )
    }
}

/** vault feed: justified grid or list rows, same anchor + rail rules */
@Composable
private fun VaultFeed(
    visible: List<VaultItem>,
    previews: Map<String, VaultPreview>,
    density: Float,
    onDensityChange: (Float) -> Unit,
    layout: String,
    sortOrder: String,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    onRequestPreview: (String) -> Unit,
    onLongPress: (VaultItem) -> Unit,
    onOpen: (VaultItem) -> Unit,
) {
    var anchorKey by remember { mutableStateOf<String?>(null) }
    val showRail = sortOrder ==
        com.imgvault.app.core.settings.AppSettings.SORT_NEWEST ||
        sortOrder == com.imgvault.app.core.settings.AppSettings.SORT_OLDEST
    if (layout == com.imgvault.app.core.settings.AppSettings.FEED_LAYOUT_LIST) {
        val initial = remember {
            entryIndexOfKey(buildListEntries(visible, { it.dayKey }), { it.id }, anchorKey)
        }
        ListFeed(
            items = visible,
            dayKeyOf = { it.dayKey },
            keyOf = { it.id },
            bottomPaddingDp = 104f,
            initialEntryIndex = initial,
            onFirstVisibleKey = { anchorKey = it },
            showRail = showRail,
        ) { item ->
            VaultListRow(
                item = item,
                preview = previews[item.id],
                selectionMode = selectionMode,
                selected = item.id in selectedIds,
                onRequestPreview = onRequestPreview,
                onLongPress = { onLongPress(item) },
                onOpen = { onOpen(item) },
            )
        }
        return
    }
    val initial = remember {
        entryIndexOfKey(
            buildGrid(
                items = visible,
                ratioOf = { it.aspectRatio },
                dayKeyOf = { it.dayKey },
                containerWidthDp = 390f,
                targetRatio = com.imgvault.app.core.settings.AppSettings
                    .gridColumnsFor(density).toFloat(),
            ),
            { it.id },
            anchorKey,
        )
    }
    JustifiedGrid(
        items = visible,
        ratioOf = { it.aspectRatio },
        dayKeyOf = { it.dayKey },
        bottomPaddingDp = 104f,
        density = density,
        onDensityChange = onDensityChange,
        keyOf = { it.id },
        initialEntryIndex = initial,
        onFirstVisibleKey = { anchorKey = it },
        showRail = showRail,
    ) { item, widthDp, heightDp ->
        VaultTile(
            item = item,
            preview = previews[item.id],
            widthDp = widthDp,
            heightDp = heightDp,
            onRequestPreview = onRequestPreview,
            selectionMode = selectionMode,
            selected = item.id in selectedIds,
            onLongPress = { onLongPress(item) },
            onOpen = { onOpen(item) },
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun VaultListRow(
    item: VaultItem,
    preview: VaultPreview?,
    selectionMode: Boolean,
    selected: Boolean,
    onRequestPreview: (String) -> Unit,
    onLongPress: () -> Unit,
    onOpen: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.045f),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (selected) BrandColors.Accent else BrandColors.OnBackground.copy(alpha = 0.08f),
                RoundedCornerShape(16.dp),
            )
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(8.dp),
        ) {
            VaultTile(
                item = item,
                preview = preview,
                widthDp = 112f,
                heightDp = 96f,
                onRequestPreview = onRequestPreview,
                selectionMode = selectionMode,
                selected = selected,
                onLongPress = onLongPress,
                onOpen = onOpen,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.pageTitle.ifBlank { item.fileName.ifBlank { "unnamed file" } },
                    style = MaterialTheme.typography.titleSmall,
                    color = BrandColors.OnBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = vaultListMeta(item),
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
                if (item.decryptError != null) {
                    Text(
                        text = item.decryptError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun vaultListMeta(item: VaultItem): String {
    val bits = mutableListOf<String>()
    item.dayKey?.let { bits += it }
    bits += when (item.kind) {
        "video" -> "Video"
        "audio" -> "Song"
        "link" -> "Link"
        "scene" -> "3D Scene"
        else -> "Image"
    }
    if (item.sizeBytes > 0) {
        bits += com.imgvault.app.ui.gallery.formatDetailBytes(item.sizeBytes)
    }
    if (item.durationLabel.isNotEmpty()) bits += item.durationLabel
    if (item.hosts.isNotEmpty()) bits += item.hosts.joinToString(", ")
    return bits.joinToString(" · ")
}

@Composable
private fun VaultChip(label: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) BrandColors.ChipSelected else BrandColors.OnBackground.copy(alpha = 0.055f),
        modifier = Modifier
            .border(
                1.dp,
                if (selected) BrandColors.ChipSelected else BrandColors.OnBackground.copy(alpha = 0.09f),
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
                color = if (selected) BrandColors.ChipSelectedText else BrandColors.Muted,
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) BrandColors.ChipSelectedCount else BrandColors.Faint,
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
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun VaultTile(
    item: VaultItem,
    preview: VaultPreview?,
    widthDp: Float,
    heightDp: Float,
    onRequestPreview: (String) -> Unit,
    onOpen: () -> Unit,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongPress: () -> Unit = {},
) {
    LaunchedEffect(item.id) { onRequestPreview(item.id) }
    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .height(heightDp.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(
                if (selected) {
                    Modifier.border(3.dp, BrandColors.Accent, RoundedCornerShape(14.dp))
                } else {
                    Modifier
                },
            )
            .combinedClickable(onClick = { onOpen() }, onLongClick = { onLongPress() }),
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
        if (selectionMode) {
            Icon(
                if (selected) Icons.Filled.CheckCircle else Icons.Filled.Close,
                contentDescription = if (selected) "Selected" else "Not selected",
                tint = if (selected) BrandColors.Accent else Color.White.copy(alpha = 0.7f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(22.dp),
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

/** create-vault form (parity #24): no config row exists yet */
@Composable
private fun CreateVaultPane(
    working: Boolean,
    error: String?,
    onCreate: (String, String) -> Unit,
) {
    var passcode by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf("") }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(72.dp))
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
                    tint = BrandColors.OnBackground,
                    modifier = Modifier.size(40.dp),
                )
            }
        }
        Spacer(Modifier.height(22.dp))
        Text(
            text = "Create Secret Vault",
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            color = BrandColors.OnBackground,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "No vault exists on this account yet. Pick a full " +
                "password — letters, symbols, everything. It unlocks " +
                "the vault here, in the extension and on the web.",
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.Muted,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "If you lose this password, the vault cannot be " +
                "recovered. There is no reset.",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        VaultPasswordField(
            label = "NEW VAULT PASSWORD",
            value = passcode,
            onValueChange = { passcode = it },
        )
        Spacer(Modifier.height(14.dp))
        VaultPasswordField(
            label = "CONFIRM PASSWORD",
            value = confirm,
            onValueChange = { confirm = it },
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { onCreate(passcode, confirm) },
            enabled = !working && passcode.isNotEmpty() && confirm.isNotEmpty(),
            shape = RoundedCornerShape(18.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BrandColors.Accent,
                contentColor = BrandColors.OnAccent,
                disabledContainerColor = BrandColors.Accent.copy(alpha = 0.4f),
                disabledContentColor = BrandColors.OnAccent.copy(alpha = 0.6f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
        ) {
            Text(
                if (working) "Creating…" else "Create vault",
                style = MaterialTheme.typography.titleMedium,
            )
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

/** change-passcode dialog (parity #24) */
@Composable
private fun ChangePasscodeDialog(
    working: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, String, String) -> Unit,
) {
    var current by remember { mutableStateOf("") }
    var newPasscode by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Change vault password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "This updates the shared vault password — the " +
                        "extension and web vault will ask for the new " +
                        "one. Items stay encrypted as they are.",
                    style = MaterialTheme.typography.bodySmall,
                )
                VaultPasswordField("CURRENT PASSWORD", current, { current = it })
                VaultPasswordField("NEW PASSWORD", newPasscode, { newPasscode = it })
                VaultPasswordField("CONFIRM NEW PASSWORD", confirm, { confirm = it })
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = !working && current.isNotEmpty() &&
                    newPasscode.isNotEmpty() && confirm.isNotEmpty(),
                onClick = { onConfirm(current, newPasscode, confirm) },
            ) { Text("Change password") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun VaultPasswordField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
) {
    var show by rememberSaveable(label) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.1.sp,
            color = BrandColors.AccentSoft,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            placeholder = { Text("Vault password", color = BrandColors.Faint) },
            visualTransformation = if (show) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { show = !show }) {
                    Icon(
                        if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (show) "Hide password" else "Show password",
                        tint = BrandColors.Muted,
                    )
                }
            },
            shape = RoundedCornerShape(18.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BrandColors.Accent,
                unfocusedBorderColor = BrandColors.OnBackground.copy(alpha = 0.14f),
                focusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                unfocusedContainerColor = BrandColors.OnBackground.copy(alpha = 0.05f),
                focusedTextColor = BrandColors.OnBackground,
                unfocusedTextColor = BrandColors.OnBackground,
                cursorColor = BrandColors.AccentSoft,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
