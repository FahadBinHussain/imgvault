@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.imgvault.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.upload.ProviderCatalog
import com.imgvault.app.data.upload.parseSyncKey

/**
 * Settings.
 *
 * The secret fields start EMPTY on purpose: a stored secret is never shown
 * back, the app only says that one is there. An empty field therefore means
 * "keep the stored value", never "delete it".
 */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenTeraBoxLogin: () -> Unit = {},
    onOpenFacebookLogin: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = viewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val secrets by viewModel.secrets.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val neonEndpoint by viewModel.neonEndpoint.collectAsStateWithLifecycle()
    val cookieSyncStatus by viewModel.cookieSyncStatus.collectAsStateWithLifecycle()
    val settingsSyncStatus by viewModel.settingsSyncStatus.collectAsStateWithLifecycle()
    val settingsSyncConflict by viewModel.settingsSyncConflict.collectAsStateWithLifecycle()

    var neonVisible by remember { mutableStateOf(false) }
    var scanError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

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

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SectionTitle("Database")
            SecretField(
                label = "Neon connection string",
                value = secrets.neonUrlDraft,
                onValueChange = viewModel::setNeonUrlDraft,
                stored = secrets.hasNeonUrl,
                allowShow = true,
                visible = neonVisible,
                onVisibleChange = { neonVisible = it },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = viewModel::testNeon) { Text("Test Neon") }
            }
            neonEndpoint?.let { endpoint ->
                Text(
                    text = "This build will contact $endpoint",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            HorizontalDivider()

            SectionTitle("Hosts")
            SecretField(
                label = "ImgBB API key",
                value = secrets.imgbbApiKeyDraft,
                onValueChange = viewModel::setImgbbApiKeyDraft,
                stored = secrets.hasImgbbApiKey,
            )
            SecretField(
                label = "Pixvid API key",
                value = secrets.pixvidApiKeyDraft,
                onValueChange = viewModel::setPixvidApiKeyDraft,
                stored = secrets.hasPixvidApiKey,
            )
            SecretField(
                label = "Filemoon API key",
                value = secrets.filemoonApiKeyDraft,
                onValueChange = viewModel::setFilemoonApiKeyDraft,
                stored = secrets.hasFilemoonApiKey,
            )
            SecretField(
                label = "uDrop key 1",
                value = secrets.udropKey1Draft,
                onValueChange = viewModel::setUdropKey1Draft,
                stored = secrets.hasUdropKey1,
            )
            SecretField(
                label = "uDrop key 2",
                value = secrets.udropKey2Draft,
                onValueChange = viewModel::setUdropKey2Draft,
                stored = secrets.hasUdropKey2,
            )
            SecretField(
                label = "Telegram bot token",
                value = secrets.telegramBotTokenDraft,
                onValueChange = viewModel::setTelegramBotTokenDraft,
                stored = secrets.hasTelegramBotToken,
            )
            SecretField(
                label = "Telegram channel",
                value = secrets.telegramChannelDraft,
                onValueChange = viewModel::setTelegramChannelDraft,
                stored = secrets.hasTelegramChannel,
                hidden = false,
            )
            SecretField(
                label = "TeraBox cookie",
                value = secrets.teraboxCookieDraft,
                onValueChange = viewModel::setTeraboxCookieDraft,
                stored = secrets.hasTeraboxCookie,
            )
            SecretField(
                label = "TeraBox jsToken",
                value = secrets.teraboxJsTokenDraft,
                onValueChange = viewModel::setTeraboxJsTokenDraft,
                stored = secrets.hasTeraboxJsToken,
            )
            OutlinedButton(
                onClick = onOpenTeraBoxLogin,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (secrets.hasTeraboxCookie) "TeraBox: logged in — tap to re-login"
                    else "Log in to TeraBox",
                )
            }
            Text(
                text = "Sign in once in the app's browser and the session stays fresh " +
                    "on its own — no more pasting a cookie that keeps expiring.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onOpenFacebookLogin,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Log in to Facebook")
            }
            Text(
                text = "For reels that need login — a shared reel extracts " +
                    "and uploads directly only when Facebook can see the video.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            SectionTitle("Cookie sync")
            Text(
                text = "The extension can push your real browser cookies to the app, " +
                    "so restricted reels download without logging in here. Paste the " +
                    "sync key the extension shows, or scan its QR code — the key " +
                    "never leaves the phone except to decrypt the mailbox row.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SecretField(
                label = "Sync key (base64url)",
                value = secrets.cookieSyncKeyDraft,
                onValueChange = viewModel::setCookieSyncKeyDraft,
                stored = secrets.hasCookieSyncKey,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { startScan() }) { Text("Scan QR") }
                OutlinedButton(onClick = viewModel::checkCookieSync) { Text("Check sync") }
            }
            cookieSyncStatus?.let { status ->
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            scanError?.let { failure ->
                Text(
                    text = failure,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider()

            SectionTitle("Cloud sync")
            Text(
                text = "Sync these settings with the cloud — the same " +
                    "public.settings row the extension reads and writes — " +
                    "so keys are pasted once, not twice. Only the keys and " +
                    "default hosts sync; the Neon connection string and the " +
                    "TeraBox cookie stay on this phone only. Sync runs only " +
                    "when you tap it, and if both sides changed it stops " +
                    "and asks you instead of overwriting anything.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = viewModel::syncSettingsNow) { Text("Sync now") }
            }
            settingsSyncStatus?.let { status ->
                Text(
                    text = status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            settingsSyncConflict?.let { fields ->
                Text(
                    text = "Both sides changed: ${fields.joinToString(", ")}. " +
                        "Pick which side wins — the other side is overwritten.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { viewModel.resolveSettingsConflict(true) }) {
                        Text("Keep mine")
                    }
                    OutlinedButton(onClick = { viewModel.resolveSettingsConflict(false) }) {
                        Text("Use cloud")
                    }
                }
            }

            HorizontalDivider()

            SectionTitle("Defaults")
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

            HorizontalDivider()

            SectionTitle("Updates")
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
                    Text(
                        text = "When on, the app checks the release manifest on " +
                            "launch and opens the Update screen when a newer " +
                            "build — or a build below the server's minimum — " +
                            "is available. When off, updates are only checked " +
                            "from the Update screen.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.updateCheckEnabled,
                    onCheckedChange = viewModel::setUpdateCheckEnabled,
                )
            }

            HorizontalDivider()

            Button(
                onClick = viewModel::save,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save")
            }
            message?.let { saved ->
                Text(
                    text = saved,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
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
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun SecretField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    stored: Boolean,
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
                            imageVector = if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (visible) "Hide" else "Show",
                        )
                    }
                }
            },
            supportingText = {
                Text(
                    text = if (stored) {
                        "A value is already stored — leave this empty to keep it."
                    } else {
                        "Not set yet."
                    },
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
        if (stored) {
            StoredChip()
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

/** the host dropdown values — from the catalog ([ProviderCatalog]), never a literal list. */
private val IMAGE_HOSTS = ProviderCatalog.IMAGE_SOURCE_OPTIONS.map { it.first }
private val VIDEO_HOSTS = ProviderCatalog.VIDEO_UPLOAD_SERVICES.map { it.key }
private val THREE_D_HOSTS = ProviderCatalog.THREE_D_SOURCE_OPTIONS.map { it.first }
