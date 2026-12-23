@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.settings

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Facebook
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.imgvault.app.R
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.backup.backupFileName
import com.imgvault.app.data.cache.AppCache
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.upload.ProviderCatalog
import com.imgvault.app.data.upload.parseSyncKey
import com.imgvault.app.ui.common.HostTile
import com.imgvault.app.ui.theme.BrandColors
import com.imgvault.app.ui.theme.BrandPalette
import com.imgvault.app.ui.theme.DaisyThemes
import com.imgvault.app.ui.theme.THEME_ID_IMGVAULT
import com.imgvault.app.ui.theme.normalizeThemeId
import com.imgvault.app.ui.theme.themeLabel
import com.imgvault.app.ui.theme.toAppPalette
import kotlinx.coroutines.launch

/**
 * Settings (redesigned 1.0.66 to the approved mockup).
 *
 * The home page is grouped summary cards — HOSTS & KEYS / SYNC / APP —
 * and every row opens its editor as a sub-page in this same screen, so
 * nothing the old one-long-form settings had is lost: the Neon
 * connection string, every host key, the TeraBox + Facebook logins,
 * cookie sync, cloud sync, the defaults and the update toggle all live
 * behind their rows, on the same ViewModel and the same global Save.
 *
 * The secret fields start EMPTY on purpose: a stored secret is never
 * shown back, the app only says that one is there. An empty field
 * therefore means "keep the stored value", never "delete it". Row
 * statuses come from [SettingsStatus] — real stored state only.
 */
private enum class SettingsPage {
    HOME, NEON, TERABOX, TELEGRAM, FILEMOON, UDROP, PIXVID, IMGBB,
    FACEBOOK, COOKIE_SYNC, CLOUD_SYNC, DEFAULTS, UPDATE, STORAGE, ABOUT, APPEARANCE,
}

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenTeraBoxLogin: () -> Unit = {},
    onOpenFacebookLogin: () -> Unit = {},
    onOpenTrash: () -> Unit = {},
    onOpenUpdate: () -> Unit = {},
    onOpenSharedLinks: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenResolve: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = viewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val secrets by viewModel.secrets.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val neonEndpoint by viewModel.neonEndpoint.collectAsStateWithLifecycle()
    val cookieSyncText by viewModel.cookieSyncStatus.collectAsStateWithLifecycle()
    val cookieSyncSummary by viewModel.cookieSyncSummary.collectAsStateWithLifecycle()
    val settingsSyncStatus by viewModel.settingsSyncStatus.collectAsStateWithLifecycle()
    val settingsSyncConflict by viewModel.settingsSyncConflict.collectAsStateWithLifecycle()
    val settingsSyncLastAtMs by viewModel.settingsSyncLastAtMs.collectAsStateWithLifecycle()
    val cacheSizeBytes by viewModel.cacheSizeBytes.collectAsStateWithLifecycle()
    val clearingCache by viewModel.clearingCache.collectAsStateWithLifecycle()
    // parity #43: the secret awaiting clear confirmation
    var pendingClear by remember { mutableStateOf<SecretField?>(null) }
    var backupBusy by remember { mutableStateOf(false) }
    var backupResult by remember { mutableStateOf<String?>(null) }
    var backupFailed by remember { mutableStateOf(false) }
    val settingsScope = rememberCoroutineScope()

    var page by remember { mutableStateOf(SettingsPage.HOME) }
    var neonVisible by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val nowMs = remember(page) { System.currentTimeMillis() }
    // the real installed version, the same PackageManager read the
    // update screen uses — never a hardcoded string
    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        } catch (e: Exception) {
            ""
        }
    }

    // Backup export (parity #39): user-picked file via SAF; the
    // export itself excludes every secret/key and reports counts.
    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) {
            backupResult = "Backup export cancelled — no file was written."
            backupFailed = false
            return@rememberLauncherForActivityResult
        }
        backupBusy = true
        backupResult = "Exporting backup…"
        backupFailed = false
        settingsScope.launch {
            try {
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IllegalStateException("The picked file could not be opened for writing.")
                val result = ServiceLocator.backupExportRepository.exportTo(output)
                backupFailed = false
                backupResult = "Backup saved: ${result.mediaItems} items, " +
                    "${result.collections} collections, ${result.shareLinks} share links, " +
                    "${AppCache.formatBytes(result.bytes)}. Secrets and keys were not included."
                Toast.makeText(context, "Backup export saved", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                backupFailed = true
                backupResult = "Backup export failed: ${e.message ?: e::class.java.simpleName}"
            } finally {
                backupBusy = false
            }
        }
    }

    BackHandler(enabled = page != SettingsPage.HOME) { page = SettingsPage.HOME }

    /**
     * Scan the extension's sync-key QR code (1.0.49). The Google code
     * scanner runs in Play services, so no camera permission is needed.
     * A scanned value is validated as a 32-byte base64url key before it
     * reaches the draft — a QR code that is not a sync key says so
     * instead of failing later at save time.
     */
    fun startScan() {
        scanError = null
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        val scanner = GmsBarcodeScanning.getClient(context, options)
        scanner.startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue?.trim().orEmpty()
                if (raw.isEmpty()) {
                    scanError = "The QR code was empty — scan the sync-key code the extension shows."
                    return@addOnSuccessListener
                }
                try {
                    parseSyncKey(raw)
                    viewModel.setCookieSyncKeyDraft(raw)
                } catch (e: IllegalArgumentException) {
                    scanError = "That QR code is not a sync key: ${e.message}"
                }
            }
            .addOnFailureListener { failure ->
                scanError = "The scan failed: ${failure.message ?: failure::class.java.simpleName}. " +
                    "The scanner module downloads on first use — check the connection and try again."
            }
            .addOnCanceledListener {
                // The user backed out of the scanner — nothing to say.
            }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BrandColors.Background),
    ) {
        // the mockup's violet glow behind the header, same as the gallery
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .background(
                    Brush.radialGradient(
                        colors = listOf(BrandColors.Accent.copy(alpha = 0.34f), Color.Transparent),
                        radius = 620f,
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 120.dp),
        ) {
            when (page) {
                SettingsPage.HOME -> SettingsHome(
                    secrets = secrets,
                    settings = settings,
                    cookieSync = cookieSyncStatus(cookieSyncSummary, nowMs),
                    cloudSync = cloudSyncStatus(settingsSyncLastAtMs, nowMs),
                    versionName = versionName,
                    cacheSizeBytes = cacheSizeBytes,
                    message = message,
                    error = error,
                    onOpen = { page = it },
                    onOpenTrash = onOpenTrash,
                    onOpenSharedLinks = onOpenSharedLinks,
                    onOpenLogs = onOpenLogs,
                    onOpenResolve = onOpenResolve,
                    backupBusy = backupBusy,
                    backupResult = backupResult,
                    backupFailed = backupFailed,
                    onBackupExport = {
                        if (!backupBusy) backupLauncher.launch(backupFileName())
                    },
                )
                else -> SettingsEditor(
                    page = page,
                    onBackHome = { page = SettingsPage.HOME },
                    content = {
                        when (page) {
                            SettingsPage.NEON -> {
                                SecretField(
                                    label = "Neon connection string",
                                    value = secrets.neonUrlDraft,
                                    onValueChange = viewModel::setNeonUrlDraft,
                                    stored = secrets.hasNeonUrl,
                                    onClear = { pendingClear = SecretField.NEON_URL },
                                    allowShow = true,
                                    visible = neonVisible,
                                    onVisibleChange = { neonVisible = it },
                                )
                                OutlinedButton(onClick = viewModel::testNeon) { Text("Test Neon") }
                                neonEndpoint?.let { endpoint ->
                                    NoteText("This build will contact $endpoint")
                                }
                            }
                            SettingsPage.TERABOX -> {
                                OutlinedButton(
                                    onClick = onOpenTeraBoxLogin,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        if (secrets.hasTeraboxCookie) {
                                            "TeraBox: logged in — tap to re-login"
                                        } else {
                                            "Log in to TeraBox"
                                        },
                                    )
                                }
                                NoteText(
                                    "Sign in once in the app's browser and the session stays fresh " +
                                        "on its own — no more pasting a cookie that keeps expiring.",
                                )
                                SecretField(
                                    label = "TeraBox cookie",
                                    value = secrets.teraboxCookieDraft,
                                    onValueChange = viewModel::setTeraboxCookieDraft,
                                    stored = secrets.hasTeraboxCookie,
                                    onClear = { pendingClear = SecretField.TERABOX_COOKIE },
                                )
                                SecretField(
                                    label = "TeraBox jsToken",
                                    value = secrets.teraboxJsTokenDraft,
                                    onValueChange = viewModel::setTeraboxJsTokenDraft,
                                    stored = secrets.hasTeraboxJsToken,
                                    onClear = { pendingClear = SecretField.TERABOX_JS_TOKEN },
                                )
                            }
                            SettingsPage.TELEGRAM -> {
                                SecretField(
                                    label = "Telegram bot token",
                                    value = secrets.telegramBotTokenDraft,
                                    onValueChange = viewModel::setTelegramBotTokenDraft,
                                    stored = secrets.hasTelegramBotToken,
                                    onClear = { pendingClear = SecretField.TELEGRAM_BOT_TOKEN },
                                )
                                SecretField(
                                    label = "Telegram channel",
                                    value = secrets.telegramChannelDraft,
                                    onValueChange = viewModel::setTelegramChannelDraft,
                                    stored = secrets.hasTelegramChannel,
                                    onClear = { pendingClear = SecretField.TELEGRAM_CHANNEL },
                                    hidden = false,
                                )
                            }
                            SettingsPage.FILEMOON -> SecretField(
                                label = "Filemoon API key",
                                value = secrets.filemoonApiKeyDraft,
                                onValueChange = viewModel::setFilemoonApiKeyDraft,
                                stored = secrets.hasFilemoonApiKey,
                                onClear = { pendingClear = SecretField.FILEMOON_API_KEY },
                            )
                            SettingsPage.UDROP -> {
                                SecretField(
                                    label = "uDrop key 1",
                                    value = secrets.udropKey1Draft,
                                    onValueChange = viewModel::setUdropKey1Draft,
                                    stored = secrets.hasUdropKey1,
                                    onClear = { pendingClear = SecretField.UDROP_KEY1 },
                                )
                                SecretField(
                                    label = "uDrop key 2",
                                    value = secrets.udropKey2Draft,
                                    onValueChange = viewModel::setUdropKey2Draft,
                                    stored = secrets.hasUdropKey2,
                                    onClear = { pendingClear = SecretField.UDROP_KEY2 },
                                )
                            }
                            SettingsPage.PIXVID -> SecretField(
                                label = "Pixvid API key",
                                value = secrets.pixvidApiKeyDraft,
                                onValueChange = viewModel::setPixvidApiKeyDraft,
                                stored = secrets.hasPixvidApiKey,
                                onClear = { pendingClear = SecretField.PIXVID_API_KEY },
                            )
                            SettingsPage.IMGBB -> SecretField(
                                label = "ImgBB API key",
                                value = secrets.imgbbApiKeyDraft,
                                onValueChange = viewModel::setImgbbApiKeyDraft,
                                stored = secrets.hasImgbbApiKey,
                                onClear = { pendingClear = SecretField.IMGBB_API_KEY },
                            )
                            SettingsPage.FACEBOOK -> {
                                OutlinedButton(
                                    onClick = onOpenFacebookLogin,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Log in to Facebook")
                                }
                                NoteText(
                                    "For reels that need login — a shared reel extracts " +
                                        "and uploads directly only when Facebook can see the video.",
                                )
                            }
                            SettingsPage.COOKIE_SYNC -> {
                                NoteText(
                                    "The extension can push your real browser cookies to the app, " +
                                        "so restricted reels download without logging in here. Paste the " +
                                        "sync key the extension shows, or scan its QR code — the key " +
                                        "never leaves the phone except to decrypt the mailbox row.",
                                )
                                SecretField(
                                    label = "Sync key (base64url)",
                                    value = secrets.cookieSyncKeyDraft,
                                    onValueChange = viewModel::setCookieSyncKeyDraft,
                                    stored = secrets.hasCookieSyncKey,
                                    onClear = { pendingClear = SecretField.COOKIE_SYNC_KEY },
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { startScan() }) { Text("Scan QR") }
                                    OutlinedButton(onClick = viewModel::checkCookieSync) {
                                        Text("Check sync")
                                    }
                                }
                                cookieSyncText?.let { status -> NoteText(status) }
                                scanError?.let { failure ->
                                    Text(
                                        text = failure,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                            SettingsPage.CLOUD_SYNC -> {
                                NoteText(
                                    "Sync these settings with the cloud — the same " +
                                        "public.settings row the extension reads and writes — " +
                                        "so keys are pasted once, not twice. Only the keys and " +
                                        "default hosts sync; the Neon connection string and the " +
                                        "TeraBox cookie stay on this phone only. Sync runs only " +
                                        "when you tap it, and if both sides changed it stops " +
                                        "and asks you instead of overwriting anything.",
                                )
                                OutlinedButton(onClick = viewModel::syncSettingsNow) {
                                    Text("Sync now")
                                }
                                settingsSyncStatus?.let { status -> NoteText(status) }
                                settingsSyncConflict?.let { fields ->
                                    Text(
                                        text = "Both sides changed: ${fields.joinToString(", ")}. " +
                                            "Pick which side wins — the other side is overwritten.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { viewModel.resolveSettingsConflict(true) },
                                        ) { Text("Keep mine") }
                                        OutlinedButton(
                                            onClick = { viewModel.resolveSettingsConflict(false) },
                                        ) { Text("Use cloud") }
                                    }
                                }
                            }
                            SettingsPage.DEFAULTS -> {
                                SettingDropdown(
                                    label = "Default image host",
                                    options = IMAGE_HOSTS,
                                    selected = settings.defaultGallerySource,
                                    onSelect = viewModel::setDefaultGallerySource,
                                )
                                SettingDropdown(
                                    label = "Default video host",
                                    options = VIDEO_HOSTS,
                                    selected = settings.defaultVideoSource,
                                    onSelect = viewModel::setDefaultVideoSource,
                                )
                                SettingDropdown(
                                    label = "Default 3D host",
                                    options = THREE_D_HOSTS,
                                    selected = settings.default3DSource,
                                    onSelect = viewModel::setDefault3DSource,
                                )
                                SettingDropdown(
                                    label = "Sort order",
                                    options = AppSettings.SORT_ORDERS,
                                    selected = settings.sortOrder,
                                    onSelect = viewModel::setSortOrder,
                                )
                            }
                            SettingsPage.UPDATE -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Check for app updates",
                                            style = MaterialTheme.typography.bodyLarge,
                                        )
                                        NoteText(
                                            "When on, the app checks the release manifest on " +
                                                "launch and opens the Update screen when a newer " +
                                                "build — or a build below the server's minimum — " +
                                                "is available. When off, updates are only checked " +
                                                "from the Update screen.",
                                        )
                                    }
                                    Switch(
                                        checked = settings.updateCheckEnabled,
                                        onCheckedChange = viewModel::setUpdateCheckEnabled,
                                    )
                                }
                                Button(
                                    onClick = onOpenUpdate,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Check for updates now")
                                }
                            }
                            SettingsPage.STORAGE -> {
                                NoteText(
                                    "The image cache and video thumbnails the app " +
                                        "keeps on the phone so tiles draw instantly. " +
                                        "Clearing frees the space; pictures re-download " +
                                        "when next shown. Uploads waiting in the queue, " +
                                        "the gallery list, settings and keys are not cache " +
                                        "and are never touched.",
                                )
                                NoteText(
                                    cacheSizeBytes?.let { size ->
                                        "Cache now: " +
                                            com.imgvault.app.data.cache.AppCache
                                                .formatBytes(size)
                                    } ?: "Measuring cache…",
                                )
                                Button(
                                    onClick = viewModel::clearCache,
                                    enabled = !clearingCache,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(if (clearingCache) "Clearing…" else "Clear cache")
                                }
                            }
                            SettingsPage.ABOUT -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Image(
                                        painter = painterResource(R.drawable.imgvault_icon),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(52.dp)
                                            .clip(RoundedCornerShape(15.dp)),
                                    )
                                    Column {
                                        Text(
                                            text = "ImgVault",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = BrandColors.OnBackground,
                                        )
                                        NoteText(
                                            if (versionName.isNotEmpty()) {
                                                "Version $versionName"
                                            } else {
                                                "Version unknown"
                                            },
                                        )
                                    }
                                }
                                NoteText("Gallery, vault and host backup.")
                            }
                            SettingsPage.APPEARANCE -> ThemePicker(
                                selectedThemeId = settings.themeId,
                                onPick = viewModel::setThemeId,
                            )
                            SettingsPage.HOME -> Unit
                        }
                    },
                    saveBar = if (page == SettingsPage.ABOUT || page == SettingsPage.STORAGE || page == SettingsPage.APPEARANCE) {
                        {
                            message?.let { saved ->
                                Text(
                                    text = saved,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = StatusOk,
                                )
                            }
                            error?.let { failure ->
                                Text(
                                    text = failure,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    } else {
                        {
                            SaveBar(
                                message = message,
                                error = error,
                                onSave = viewModel::save,
                            )
                        }
                    },
                )
            }
        }
    }

    pendingClear?.let { field ->
        AlertDialog(
            onDismissRequest = { pendingClear = null },
            title = { Text("Clear ${field.label}?") },
            text = {
                Text(
                    "The stored value is deleted from this phone. " +
                        "Anything that needs it stops working until a new " +
                        "value is saved. This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingClear = null
                    viewModel.clearSecret(field)
                }) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingClear = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SettingsHome(
    secrets: SecretState,
    settings: AppSettings,
    cookieSync: RowStatus,
    cloudSync: RowStatus,
    versionName: String,
    cacheSizeBytes: Long?,
    message: String?,
    error: String?,
    onOpen: (SettingsPage) -> Unit,
    onOpenTrash: () -> Unit,
    onOpenSharedLinks: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenResolve: () -> Unit = {},
    backupBusy: Boolean = false,
    backupResult: String? = null,
    backupFailed: Boolean = false,
    onBackupExport: () -> Unit = {},
) {
    // header: the real icon tile + title + subtitle (the approved mockup)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.padding(bottom = 4.dp),
    ) {
        Image(
            painter = painterResource(R.drawable.imgvault_icon),
            contentDescription = null,
            modifier = Modifier
                .size(42.dp)
                .clip(RoundedCornerShape(13.dp)),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineSmall,
                color = BrandColors.OnBackground,
                maxLines = 1,
            )
            Text(
                text = "Hosts, sync and updates",
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Muted,
                maxLines = 1,
            )
        }
    }
    message?.let { saved ->
        Text(
            text = saved,
            style = MaterialTheme.typography.bodyMedium,
            color = StatusOk,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
    error?.let { failure ->
        Text(
            text = failure,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 10.dp),
        )
    }

    SectionLabel("Hosts & keys")
    SettingsCard {
        SummaryRow(
            hostKey = "terabox",
            title = "TeraBox",
            status = teraboxStatus(secrets.hasTeraboxCookie, secrets.hasTeraboxJsToken),
            onClick = { onOpen(SettingsPage.TERABOX) },
        )
        RowDivider()
        SummaryRow(
            hostKey = "telegram",
            title = "Telegram",
            status = telegramStatus(secrets.hasTelegramBotToken, secrets.hasTelegramChannel),
            onClick = { onOpen(SettingsPage.TELEGRAM) },
        )
        RowDivider()
        SummaryRow(
            hostKey = "filemoon",
            title = "Filemoon",
            status = apiKeyStatus("Video host", secrets.hasFilemoonApiKey),
            onClick = { onOpen(SettingsPage.FILEMOON) },
        )
        RowDivider()
        SummaryRow(
            hostKey = "udrop",
            title = "uDrop",
            status = udropStatus(secrets.hasUdropKey1, secrets.hasUdropKey2),
            onClick = { onOpen(SettingsPage.UDROP) },
        )
        RowDivider()
        SummaryRow(
            hostKey = "pixvid",
            title = "Pixvid",
            status = apiKeyStatus("Image host", secrets.hasPixvidApiKey),
            onClick = { onOpen(SettingsPage.PIXVID) },
        )
        RowDivider()
        SummaryRow(
            hostKey = "imgbb",
            title = "ImgBB",
            status = apiKeyStatus("Image host", secrets.hasImgbbApiKey),
            onClick = { onOpen(SettingsPage.IMGBB) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Storage,
            title = "Neon database",
            status = neonStatus(secrets.hasNeonUrl),
            onClick = { onOpen(SettingsPage.NEON) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Facebook,
            title = "Facebook",
            status = RowStatus(
                subtitle = "Login for restricted reels",
                value = "Open",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = { onOpen(SettingsPage.FACEBOOK) },
        )
    }

    SectionLabel("Sync")
    SettingsCard {
        SummaryRow(
            icon = Icons.Filled.VpnKey,
            title = "Cookie sync",
            status = cookieSync,
            onClick = { onOpen(SettingsPage.COOKIE_SYNC) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Sync,
            title = "Settings cloud sync",
            status = cloudSync,
            onClick = { onOpen(SettingsPage.CLOUD_SYNC) },
        )
    }

    SectionLabel("App")
    SettingsCard {
        SummaryRow(
            icon = Icons.Filled.Palette,
            title = "Appearance",
            status = RowStatus(
                subtitle = "Theme: ${themeLabel(settings.themeId)} · ${DaisyThemes.size} daisyUI themes",
                value = "Pick",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = { onOpen(SettingsPage.APPEARANCE) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Download,
            title = "App update",
            status = RowStatus(
                subtitle = if (versionName.isNotEmpty()) {
                    "Version $versionName"
                } else {
                    "Version unknown"
                },
                value = "Check",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = { onOpen(SettingsPage.UPDATE) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Tune,
            title = "Defaults",
            status = RowStatus(
                subtitle = "Image ${settings.defaultGallerySource} · " +
                    "Video ${settings.defaultVideoSource}",
                value = "Edit",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = { onOpen(SettingsPage.DEFAULTS) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Delete,
            title = "Trash",
            status = RowStatus(
                subtitle = "Restore or delete forever",
                value = "Open",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = onOpenTrash,
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Link,
            title = "Shared links",
            status = RowStatus(
                subtitle = "Public links you created — copy or revoke",
                value = "Open",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = onOpenSharedLinks,
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.History,
            title = "Upload logs",
            status = RowStatus(
                subtitle = "Every upload run, result and reason",
                value = "Open",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = onOpenLogs,
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.HealthAndSafety,
            title = "Resolve",
            status = RowStatus(
                subtitle = "Host integrity — broken copies and orphan files",
                value = "Open",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = onOpenResolve,
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Download,
            title = "Backup export",
            status = RowStatus(
                subtitle = backupResult
                    ?: "Library metadata JSON — secrets never included",
                value = if (backupBusy) "Exporting…" else "Export",
                tone = if (backupFailed) StatusTone.BAD else StatusTone.NEUTRAL,
            ),
            onClick = onBackupExport,
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Storage,
            title = "Storage",
            status = RowStatus(
                subtitle = if (cacheSizeBytes != null) {
                    "Cache ${com.imgvault.app.data.cache.AppCache.formatBytes(cacheSizeBytes)}"
                } else {
                    "Measuring cache…"
                },
                value = "Clear",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = { onOpen(SettingsPage.STORAGE) },
        )
        RowDivider()
        SummaryRow(
            icon = Icons.Filled.Info,
            title = "About ImgVault",
            status = RowStatus(
                subtitle = "Gallery, vault and host backup",
                value = "",
                tone = StatusTone.NEUTRAL,
            ),
            onClick = { onOpen(SettingsPage.ABOUT) },
        )
    }
}

/** an editor sub-page: back row, the page's fields in a card, the global Save. */
@Composable
private fun SettingsEditor(
    page: SettingsPage,
    onBackHome: () -> Unit,
    content: @Composable () -> Unit,
    saveBar: (@Composable () -> Unit)?,
) {
    val (title, subtitle) = when (page) {
        SettingsPage.NEON -> "Neon database" to "The connection string stays on this phone"
        SettingsPage.TERABOX -> "TeraBox" to "Login, session cookie and jsToken"
        SettingsPage.TELEGRAM -> "Telegram" to "Bot token and channel"
        SettingsPage.FILEMOON -> "Filemoon" to "Video host API key"
        SettingsPage.UDROP -> "uDrop" to "Both API keys"
        SettingsPage.PIXVID -> "Pixvid" to "Image host API key"
        SettingsPage.IMGBB -> "ImgBB" to "Image host API key"
        SettingsPage.FACEBOOK -> "Facebook" to "Login for restricted reels"
        SettingsPage.COOKIE_SYNC -> "Cookie sync" to "Browser cookies from the extension"
        SettingsPage.CLOUD_SYNC -> "Settings cloud sync" to "Manual sync with the extension"
        SettingsPage.DEFAULTS -> "Defaults" to "Default hosts and sort order"
        SettingsPage.UPDATE -> "App update" to "Automatic checks and manual check"
        SettingsPage.STORAGE -> "Storage" to "Image and thumbnail cache"
        SettingsPage.ABOUT -> "About ImgVault" to "Gallery, vault and host backup"
        SettingsPage.APPEARANCE -> "Appearance" to "ImgVault + every daisyUI theme — tap applies instantly"
        SettingsPage.HOME -> "Settings" to "Hosts, sync and updates"
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.padding(bottom = 14.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = BrandColors.OnBackground.copy(alpha = 0.06f),
            modifier = Modifier
                .size(42.dp)
                .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(50))
                .clickable(onClick = onBackHome),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to Settings",
                    tint = BrandColors.OnBackground,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = BrandColors.OnBackground,
                maxLines = 1,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    SettingsCard {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            content()
        }
    }
    saveBar?.let { bar ->
        Column(
            modifier = Modifier.padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            bar()
        }
    }
}

@Composable
private fun SaveBar(message: String?, error: String?, onSave: () -> Unit) {
    Button(
        onClick = onSave,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Save")
    }
    message?.let { saved ->
        Text(
            text = saved,
            style = MaterialTheme.typography.bodyMedium,
            color = StatusOk,
        )
    }
    error?.let { failure ->
        Text(
            text = failure,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.1.sp,
        color = BrandColors.Faint,
        modifier = Modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp),
    )
}

@Composable
private fun SettingsCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = BrandColors.OnBackground.copy(alpha = 0.05f),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, BrandColors.OnBackground.copy(alpha = 0.09f), RoundedCornerShape(20.dp)),
    ) {
        Column { content() }
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(
        color = BrandColors.OnBackground.copy(alpha = 0.06f),
        modifier = Modifier.padding(start = 62.dp),
    )
}

@Composable
private fun SummaryRow(
    title: String,
    status: RowStatus,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    hostKey: String? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        if (hostKey != null) {
            // host rows draw the host's real brand icon, same tile as
            // the queue/detail/resolve host rows
            HostTile(hostKey = hostKey, modifier = Modifier.size(34.dp))
        } else if (icon != null) {
            Surface(
                shape = RoundedCornerShape(11.dp),
                color = BrandColors.Accent.copy(alpha = 0.18f),
                modifier = Modifier.size(34.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        icon,
                        contentDescription = null,
                        tint = BrandColors.AccentSoft,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = BrandColors.OnBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = status.subtitle,
                fontSize = 12.sp,
                color = BrandColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (status.value.isNotEmpty()) {
            Text(
                text = status.value,
                fontSize = 12.5.sp,
                color = when (status.tone) {
                    StatusTone.OK -> StatusOk
                    StatusTone.WARN -> StatusWarn
                    StatusTone.BAD -> StatusBad
                    StatusTone.NEUTRAL -> BrandColors.Muted
                },
                maxLines = 1,
            )
        }
        Icon(
            Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = BrandColors.Faint,
            modifier = Modifier.size(17.dp),
        )
    }
}

@Composable
private fun NoteText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SecretField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    stored: Boolean,
    onClear: (() -> Unit)? = null,
    hidden: Boolean = true,
    allowShow: Boolean = false,
    visible: Boolean = false,
    onVisibleChange: (Boolean) -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = true,
            visualTransformation = if (hidden && !visible) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            trailingIcon = {
                if (allowShow) {
                    IconButton(onClick = { onVisibleChange(!visible) }) {
                        Icon(
                            imageVector = if (visible) {
                                Icons.Filled.VisibilityOff
                            } else {
                                Icons.Filled.Visibility
                            },
                            contentDescription = if (visible) "Hide" else "Show",
                        )
                    }
                }
            },
            supportingText = {
                Text(
                    text = if (stored) {
                        "A value is already stored — leave this empty to keep it, " +
                            "or clear it below."
                    } else {
                        "Not set yet."
                    },
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (stored) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StoredChip()
                // parity #43: deleting a stored key is explicit and
                // confirmed — an empty field never silently keeps or
                // silently deletes anything.
                if (onClear != null) {
                    TextButton(onClick = onClear) {
                        Text(
                            "Clear stored value",
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

/** the chip that says "there is a value here" without showing it */
@Composable
private fun StoredChip() {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            text = "set",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun SettingDropdown(
    label: String,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
        )
        Box {
            OutlinedButton(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = selected,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option) },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

// the mockup's status colours (.ok / .warn / .bad in pages.html)
private val StatusOk: Color get() = BrandColors.Success
private val StatusWarn: Color get() = BrandColors.Warning
private val StatusBad: Color get() = BrandColors.Error

/** the host dropdown values — from the catalog ([ProviderCatalog]), never a literal list. */
private val IMAGE_HOSTS = ProviderCatalog.IMAGE_SOURCE_OPTIONS.map { it.first }
private val VIDEO_HOSTS = ProviderCatalog.VIDEO_UPLOAD_SERVICES.map { it.key }
private val THREE_D_HOSTS = ProviderCatalog.THREE_D_SOURCE_OPTIONS.map { it.first }

/**
 * Theme picker (1.0.90): the brand theme first, then all 35 daisyUI
 * themes in daisyUI's order. Each card previews its own palette
 * (page, primary, secondary, accent) and a tap applies instantly —
 * the whole app, this page included, recolors behind the tap.
 */
@Composable
private fun ThemePicker(
    selectedThemeId: String,
    onPick: (String) -> Unit,
) {
    val selected = normalizeThemeId(selectedThemeId)
    NoteText(
        "ImgVault is the brand theme. The rest are daisyUI's built-in " +
            "themes, ported colour for colour — light and dark.",
    )
    val entries = listOf(
        Triple(THEME_ID_IMGVAULT, "ImgVault", BrandPalette),
    ) + DaisyThemes.map { Triple(it.id, it.label, it.toAppPalette()) }
    entries.chunked(2).forEach { row ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            row.forEach { (id, label, palette) ->
                val isSelected = id == selected
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.background)
                        .border(
                            width = if (isSelected) 2.dp else 1.dp,
                            color = if (isSelected) {
                                BrandColors.Accent
                            } else {
                                palette.outline
                            },
                            shape = RoundedCornerShape(16.dp),
                        )
                        .clickable { onPick(id) }
                        .padding(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(palette.accent, palette.dot, palette.surfaceVariant)
                            .forEach { swatch ->
                                Box(
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(swatch)
                                        .border(
                                            1.dp,
                                            palette.outline,
                                            RoundedCornerShape(6.dp),
                                        ),
                                )
                            }
                        if (isSelected) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = "Selected theme",
                                tint = palette.accent,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleSmall,
                        color = palette.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Text(
                        text = if (palette.isDark) "Dark" else "Light",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                        maxLines = 1,
                    )
                }
            }
            if (row.size == 1) {
                Box(modifier = Modifier.weight(1f))
            }
        }
    }
}
