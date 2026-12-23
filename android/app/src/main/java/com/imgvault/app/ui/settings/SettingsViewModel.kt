package com.imgvault.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.core.settings.SettingsSyncResult
import com.imgvault.app.data.upload.CookieSync
import com.imgvault.app.data.upload.parseSyncKey
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the Settings screen knows about the secrets.
 *
 * Only the FLAGS ever leave the vault: the app never shows a stored secret
 * back, so the fields start empty and a "set" chip says that a value is
 * already there. The drafts are what the user typed in this session.
 */
data class SecretState(
    val hasNeonUrl: Boolean = false,
    val hasTelegramBotToken: Boolean = false,
    val hasTelegramChannel: Boolean = false,
    val hasImgbbApiKey: Boolean = false,
    val hasPixvidApiKey: Boolean = false,
    val hasFilemoonApiKey: Boolean = false,
    val hasUdropKey1: Boolean = false,
    val hasUdropKey2: Boolean = false,
    val hasTeraboxCookie: Boolean = false,
    val hasTeraboxJsToken: Boolean = false,
    val hasCookieSyncKey: Boolean = false,
    val neonUrlDraft: String = "",
    val telegramBotTokenDraft: String = "",
    val telegramChannelDraft: String = "",
    val imgbbApiKeyDraft: String = "",
    val pixvidApiKeyDraft: String = "",
    val teraboxCookieDraft: String = "",
    val filemoonApiKeyDraft: String = "",
    val udropKey1Draft: String = "",
    val udropKey2Draft: String = "",
    val teraboxJsTokenDraft: String = "",
    val cookieSyncKeyDraft: String = "",
)

/**
 * One stored secret an editor can clear (parity #43). The label is
 * what the confirm dialog and the result message name — never the
 * value.
 */
enum class SecretField(val label: String) {
    NEON_URL("Neon connection string"),
    TELEGRAM_BOT_TOKEN("Telegram bot token"),
    TELEGRAM_CHANNEL("Telegram channel"),
    IMGBB_API_KEY("ImgBB API key"),
    PIXVID_API_KEY("Pixvid API key"),
    FILEMOON_API_KEY("Filemoon API key"),
    UDROP_KEY1("uDrop key 1"),
    UDROP_KEY2("uDrop key 2"),
    TERABOX_COOKIE("TeraBox session"),
    TERABOX_JS_TOKEN("TeraBox jsToken"),
    COOKIE_SYNC_KEY("Cookie sync key"),
}

/**
 * Settings.
 *
 * The plain preferences live in DataStore and the secrets in the
 * Keystore-backed store — the screen only ever sees the plain ones and the
 * "is it set" flags of the secrets.
 */
class SettingsViewModel : ViewModel() {

    private val repository = ServiceLocator.settings

    val settings: StateFlow<AppSettings> = repository.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _secrets = MutableStateFlow(SecretState())
    val secrets: StateFlow<SecretState> = _secrets.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** the endpoint the Neon connection string resolves to — never the string */
    private val _neonEndpoint = MutableStateFlow<String?>(null)
    val neonEndpoint: StateFlow<String?> = _neonEndpoint.asStateFlow()

    /**
     * The cookie-sync status line (1.0.49): key set / not set, and the last
     * sync's push time from the mailbox when it can be read. Never the key
     * itself, never a cookie value.
     */
    private val _cookieSyncStatus = MutableStateFlow<String?>(null)
    val cookieSyncStatus: StateFlow<String?> = _cookieSyncStatus.asStateFlow()

    /**
     * The settings-sync status line: last sync time, or the conflict
     * the last sync stopped at. Never a secret — only times and field
     * names.
     */
    private val _settingsSyncStatus = MutableStateFlow<String?>(null)
    val settingsSyncStatus: StateFlow<String?> = _settingsSyncStatus.asStateFlow()

    /** the fields both sides changed, while a conflict is pending — null when there is none. */
    private val _settingsSyncConflict = MutableStateFlow<List<String>?>(null)
    val settingsSyncConflict: StateFlow<List<String>?> = _settingsSyncConflict.asStateFlow()

    /**
     * The structured cookie-sync state behind the summary row (1.0.66):
     * key set, the mailbox push time + cookie count when read. Null
     * until the first read lands — the row says "Checking", not a guess.
     */
    private val _cookieSyncSummary = MutableStateFlow<CookieSyncSummary?>(null)
    val cookieSyncSummary: StateFlow<CookieSyncSummary?> = _cookieSyncSummary.asStateFlow()

    /** when settings cloud sync last ran (epoch ms) — null/0 = never. */
    private val _settingsSyncLastAtMs = MutableStateFlow<Long?>(null)
    val settingsSyncLastAtMs: StateFlow<Long?> = _settingsSyncLastAtMs.asStateFlow()

    /**
     * Disposable-cache size in bytes (parity #43) — null until the
     * first measure lands; the row says "Measuring…" rather than
     * guessing a number.
     */
    private val _cacheSizeBytes = MutableStateFlow<Long?>(null)
    val cacheSizeBytes: StateFlow<Long?> = _cacheSizeBytes.asStateFlow()

    private val _clearingCache = MutableStateFlow(false)
    val clearingCache: StateFlow<Boolean> = _clearingCache.asStateFlow()

    init {
        refreshSecretFlags()
        refreshCookieSyncStatus()
        refreshSettingsSyncStatus()
        refreshCacheSize()
    }

    fun setNeonUrlDraft(value: String) = setDraft { it.copy(neonUrlDraft = value) }

    fun setTelegramBotTokenDraft(value: String) = setDraft { it.copy(telegramBotTokenDraft = value) }

    fun setTelegramChannelDraft(value: String) = setDraft { it.copy(telegramChannelDraft = value) }

    fun setImgbbApiKeyDraft(value: String) = setDraft { it.copy(imgbbApiKeyDraft = value) }

    fun setPixvidApiKeyDraft(value: String) = setDraft { it.copy(pixvidApiKeyDraft = value) }

    fun setFilemoonApiKeyDraft(value: String) = setDraft { it.copy(filemoonApiKeyDraft = value) }

    fun setUdropKey1Draft(value: String) = setDraft { it.copy(udropKey1Draft = value) }

    fun setUdropKey2Draft(value: String) = setDraft { it.copy(udropKey2Draft = value) }

    fun setTeraboxCookieDraft(value: String) = setDraft { it.copy(teraboxCookieDraft = value) }
    fun setTeraboxJsTokenDraft(value: String) = setDraft { it.copy(teraboxJsTokenDraft = value) }
    fun setCookieSyncKeyDraft(value: String) = setDraft { it.copy(cookieSyncKeyDraft = value) }

    fun setDefaultGallerySource(value: String) {
        viewModelScope.launch { repository.setDefaultGallerySource(value) }
    }

    fun setDefaultVideoSource(value: String) {
        viewModelScope.launch { repository.setDefaultVideoSource(value) }
    }

    fun setDefault3DSource(value: String) {
        viewModelScope.launch { repository.setDefault3DSource(value) }
    }

    fun setSortOrder(value: String) {
        viewModelScope.launch { repository.setSortOrder(value) }
    }

    /** theme pick applies instantly app-wide and persists (1.0.90) */
    fun setThemeId(value: String) {
        com.imgvault.app.ui.theme.ThemeState.apply(value)
        viewModelScope.launch { repository.setThemeId(value) }
    }

    fun setUpdateCheckEnabled(value: Boolean) {
        viewModelScope.launch { repository.setUpdateCheckEnabled(value) }
    }

    /**
     * Persist everything.
     *
     * An empty draft leaves the stored secret alone: the app never shows a
     * secret back, so an empty field means "keep what is stored", not "delete
     * it".
     */
    fun save() {
        viewModelScope.launch {
            _error.value = null
            _message.value = null
            try {
                val drafts = _secrets.value
                withContext(Dispatchers.IO) {
                    if (drafts.neonUrlDraft.isNotBlank()) {
                        repository.neonUrl = drafts.neonUrlDraft.trim()
                    }
                    if (drafts.telegramBotTokenDraft.isNotBlank()) {
                        repository.telegramBotToken = drafts.telegramBotTokenDraft.trim()
                    }
                    if (drafts.telegramChannelDraft.isNotBlank()) {
                        repository.telegramChannel = drafts.telegramChannelDraft.trim()
                    }
                    if (drafts.imgbbApiKeyDraft.isNotBlank()) {
                        repository.imgbbApiKey = drafts.imgbbApiKeyDraft.trim()
                    }
                    if (drafts.pixvidApiKeyDraft.isNotBlank()) {
                        repository.pixvidApiKey = drafts.pixvidApiKeyDraft.trim()
                    }
                    if (drafts.filemoonApiKeyDraft.isNotBlank()) {
                        repository.filemoonApiKey = drafts.filemoonApiKeyDraft.trim()
                    }
                    if (drafts.udropKey1Draft.isNotBlank()) {
                        repository.udropKey1 = drafts.udropKey1Draft.trim()
                    }
                    if (drafts.udropKey2Draft.isNotBlank()) {
                        repository.udropKey2 = drafts.udropKey2Draft.trim()
                    }
                    if (drafts.teraboxCookieDraft.isNotBlank()) {
                        repository.teraboxCookie = drafts.teraboxCookieDraft.trim()
                    }
                    if (drafts.teraboxJsTokenDraft.isNotBlank()) {
                        repository.teraboxJsToken = drafts.teraboxJsTokenDraft.trim()
                        repository.teraboxJsTokenAtMs = System.currentTimeMillis()
                    }
                    if (drafts.cookieSyncKeyDraft.isNotBlank()) {
                        // A bad key must fail HERE, with the reason on
                        // screen — never save a key that can only fail
                        // later as a cryptic decrypt error.
                        val key = drafts.cookieSyncKeyDraft.trim()
                        parseSyncKey(key)
                        repository.cookieSyncKey = key
                    }
                }
                val current = settings.value
                repository.setDefaultGallerySource(current.defaultGallerySource)
                repository.setDefaultVideoSource(current.defaultVideoSource)
                repository.setDefault3DSource(current.default3DSource)
                repository.setSortOrder(current.sortOrder)
                repository.setUpdateCheckEnabled(current.updateCheckEnabled)
                refreshSecretFlags()
                refreshCookieSyncStatus()
                _message.value = "Saved"
            } catch (error: Exception) {
                _error.value = error.message
                    ?: "The settings could not be saved: ${error::class.java.simpleName}"
            }
        }
    }

    /**
     * Delete one stored secret (parity #43). An empty draft on Save
     * still means "keep what is stored" — that stays, and the field
     * says so — but clearing is now an explicit, confirmed action
     * instead of impossible. The draft for the field is dropped too,
     * so a stale typed value cannot resurrect it on the next Save.
     * Clearing the TeraBox session clears its captured tokens with
     * it (cookie + jsToken + bdstoken + dp-logid are one session).
     * The result is named in [message]/[error] — never silent.
     */
    fun clearSecret(field: SecretField) {
        viewModelScope.launch {
            _error.value = null
            _message.value = null
            try {
                withContext(Dispatchers.IO) {
                    when (field) {
                        SecretField.NEON_URL -> repository.neonUrl = null
                        SecretField.TELEGRAM_BOT_TOKEN -> repository.telegramBotToken = null
                        SecretField.TELEGRAM_CHANNEL -> repository.telegramChannel = null
                        SecretField.IMGBB_API_KEY -> repository.imgbbApiKey = null
                        SecretField.PIXVID_API_KEY -> repository.pixvidApiKey = null
                        SecretField.FILEMOON_API_KEY -> repository.filemoonApiKey = null
                        SecretField.UDROP_KEY1 -> repository.udropKey1 = null
                        SecretField.UDROP_KEY2 -> repository.udropKey2 = null
                        SecretField.TERABOX_COOKIE -> {
                            repository.teraboxCookie = null
                            repository.teraboxJsToken = null
                            repository.teraboxBdstoken = null
                            repository.teraboxDpLogid = null
                            repository.teraboxJsTokenAtMs = 0L
                        }
                        SecretField.TERABOX_JS_TOKEN -> {
                            repository.teraboxJsToken = null
                            repository.teraboxJsTokenAtMs = 0L
                        }
                        SecretField.COOKIE_SYNC_KEY -> repository.cookieSyncKey = null
                    }
                }
                _secrets.value = when (field) {
                    SecretField.NEON_URL -> _secrets.value.copy(neonUrlDraft = "")
                    SecretField.TELEGRAM_BOT_TOKEN ->
                        _secrets.value.copy(telegramBotTokenDraft = "")
                    SecretField.TELEGRAM_CHANNEL ->
                        _secrets.value.copy(telegramChannelDraft = "")
                    SecretField.IMGBB_API_KEY -> _secrets.value.copy(imgbbApiKeyDraft = "")
                    SecretField.PIXVID_API_KEY -> _secrets.value.copy(pixvidApiKeyDraft = "")
                    SecretField.FILEMOON_API_KEY ->
                        _secrets.value.copy(filemoonApiKeyDraft = "")
                    SecretField.UDROP_KEY1 -> _secrets.value.copy(udropKey1Draft = "")
                    SecretField.UDROP_KEY2 -> _secrets.value.copy(udropKey2Draft = "")
                    SecretField.TERABOX_COOKIE ->
                        _secrets.value.copy(teraboxCookieDraft = "", teraboxJsTokenDraft = "")
                    SecretField.TERABOX_JS_TOKEN ->
                        _secrets.value.copy(teraboxJsTokenDraft = "")
                    SecretField.COOKIE_SYNC_KEY ->
                        _secrets.value.copy(cookieSyncKeyDraft = "")
                }
                refreshSecretFlags()
                if (field == SecretField.COOKIE_SYNC_KEY) refreshCookieSyncStatus()
                _message.value = "${field.label} cleared"
            } catch (error: Exception) {
                _error.value = "The ${field.label} could not be cleared: " +
                    (error.message ?: error::class.java.simpleName)
            }
        }
    }

    /** measure the disposable caches for the Storage row */
    fun refreshCacheSize() {
        viewModelScope.launch {
            _cacheSizeBytes.value = try {
                com.imgvault.app.data.cache.AppCache.sizeBytes(
                    ServiceLocator.appContextForWork(),
                )
            } catch (error: Exception) {
                null
            }
        }
    }

    /**
     * Clear the disposable caches (parity #43) and name the real
     * freed size. Upload-queue files, the gallery cache, settings
     * and secrets are data, not cache — untouched.
     */
    fun clearCache() {
        if (_clearingCache.value) return
        viewModelScope.launch {
            _clearingCache.value = true
            _error.value = null
            _message.value = null
            try {
                val freed = com.imgvault.app.data.cache.AppCache.clear(
                    ServiceLocator.appContextForWork(),
                )
                _message.value = "Cache cleared — freed " +
                    com.imgvault.app.data.cache.AppCache.formatBytes(freed)
                refreshCacheSize()
            } catch (error: Exception) {
                _error.value = "The cache could not be cleared: " +
                    (error.message ?: error::class.java.simpleName)
            } finally {
                _clearingCache.value = false
            }
        }
    }

    /**
     * Show which endpoint the connection string reaches, so the user can see
     * what the app is about to talk to. The connection string itself stays
     * hidden — it carries the database password.
     */
    fun testNeon() {
        viewModelScope.launch {
            val draft = _secrets.value.neonUrlDraft.trim()
            val stored = withContext(Dispatchers.IO) { repository.neonUrl }
            val connection = draft.ifEmpty { stored.orEmpty() }
            if (connection.isBlank()) {
                _neonEndpoint.value = null
                _error.value = "No Neon connection string is configured yet. Paste one first."
                return@launch
            }
            try {
                val endpoint = NeonClient.buildEndpoint(connection)
                _neonEndpoint.value = endpoint
                _error.value = null
            } catch (error: Exception) {
                _neonEndpoint.value = null
                _error.value = "The Neon connection string could not be parsed: " +
                    (error.message ?: error::class.java.simpleName)
            }
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    /**
     * Re-read the cookie-sync status (1.0.49). The "Check sync" button
     * forces a fresh mailbox read; the Settings-open read uses the cache.
     * A corrupt blob is a status line, not a crash — but it stays loud:
     * the message names the failure.
     */
    fun checkCookieSync() = refreshCookieSyncStatus(forceRefresh = true)

    fun refreshCookieSyncStatus(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            val hasKey = withContext(Dispatchers.IO) { !repository.cookieSyncKey.isNullOrBlank() }
            if (!hasKey) {
                _cookieSyncSummary.value = CookieSyncSummary(hasKey = false)
                _cookieSyncStatus.value =
                    "No sync key set — paste the key from the extension or scan its QR code."
                return@launch
            }
            try {
                val synced = withContext(Dispatchers.IO) {
                    ServiceLocator.cookieSync.fetchSyncedCookies(forceRefresh)
                }
                _cookieSyncSummary.value = CookieSyncSummary(
                    hasKey = true,
                    pushedAtMs = synced?.pushedAt?.toEpochMilli(),
                    cookieCount = synced?.cookies?.size,
                    stale = synced?.stale ?: false,
                )
                _cookieSyncStatus.value = when {
                    synced == null ->
                        "Key set. No sync pushed yet — push one from the extension."
                    synced.stale ->
                        "Key set. Last sync pushed ${synced.pushedAt} (${synced.cookies.size} cookie(s)). " +
                            CookieSync.STALE_NOTE
                    else ->
                        "Key set. Last sync pushed ${synced.pushedAt} (${synced.cookies.size} cookie(s))."
                }
            } catch (e: Exception) {
                _cookieSyncSummary.value = CookieSyncSummary(hasKey = true, readFailed = true)
                _cookieSyncStatus.value =
                    "Key set, but the mailbox could not be read: ${e.message}"
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    /**
     * One explicit settings-sync run ("Sync now" in Settings). The
     * result lands on the status line — up to date, pulled, pushed,
     * merged, or the conflict, which names the fields both sides
     * changed and waits for the user's pick. A Neon failure is a
     * status line too, never a crash — but it stays loud: the
     * message names the failure.
     */
    fun syncSettingsNow() {
        viewModelScope.launch {
            _settingsSyncStatus.value = "Syncing settings with the cloud…"
            try {
                val result = withContext(Dispatchers.IO) { ServiceLocator.settingsSync.sync() }
                when (result) {
                    is SettingsSyncResult.UpToDate -> {
                        _settingsSyncConflict.value = null
                        _settingsSyncStatus.value = "Settings are up to date — ${lastSyncText()}."
                    }
                    is SettingsSyncResult.Pushed -> {
                        _settingsSyncConflict.value = null
                        _settingsSyncStatus.value = "Pushed this phone's settings to the cloud — ${lastSyncText()}."
                    }
                    is SettingsSyncResult.Pulled -> {
                        _settingsSyncConflict.value = null
                        refreshSecretFlags()
                        _settingsSyncStatus.value = "Pulled the cloud settings onto this phone — ${lastSyncText()}."
                    }
                    is SettingsSyncResult.Merged -> {
                        _settingsSyncConflict.value = null
                        refreshSecretFlags()
                        _settingsSyncStatus.value = "Merged — empty fields were filled from the other side — ${lastSyncText()}."
                    }
                    is SettingsSyncResult.Conflict -> {
                        _settingsSyncConflict.value = result.fields
                        _settingsSyncStatus.value =
                            "CONFLICT — both this phone and the cloud changed: " +
                                "${result.fields.joinToString(", ")}. " +
                                "Pick which side wins below. Nothing was overwritten."
                    }
                    is SettingsSyncResult.NoNeon -> {
                        _settingsSyncStatus.value =
                            "Neon is not configured — sync needs the Neon connection string in Settings first."
                    }
                }
            } catch (e: Exception) {
                _settingsSyncStatus.value =
                    "Settings sync failed: ${e.message ?: e::class.java.simpleName}. Nothing was overwritten."
            }
        }
    }

    /**
     * Resolve the pending conflict with the user's pick: keep this
     * phone's values (the cloud row is overwritten) or take the
     * cloud's (this phone's values are overwritten). Either way the
     * choice is explicit — this never runs on its own.
     */
    fun resolveSettingsConflict(keepLocal: Boolean) {
        viewModelScope.launch {
            _settingsSyncStatus.value = "Applying your pick…"
            try {
                val result = withContext(Dispatchers.IO) {
                    ServiceLocator.settingsSync.resolveLastConflict(keepLocal)
                }
                _settingsSyncConflict.value = null
                refreshSecretFlags()
                _settingsSyncStatus.value = when (result) {
                    is SettingsSyncResult.Pushed ->
                        "Kept this phone's settings — the cloud row now matches this phone — ${lastSyncText()}."
                    is SettingsSyncResult.Pulled ->
                        "Took the cloud settings — this phone now matches the cloud — ${lastSyncText()}."
                    else -> "Sync finished — ${lastSyncText()}."
                }
            } catch (e: Exception) {
                _settingsSyncStatus.value =
                    "Could not apply your pick: ${e.message ?: e::class.java.simpleName}. Nothing was overwritten."
            }
        }
    }

    fun refreshSettingsSyncStatus() {
        viewModelScope.launch {
            val lastAt = withContext(Dispatchers.IO) { repository.syncLastAtMs() }
            _settingsSyncLastAtMs.value = lastAt
            _settingsSyncStatus.value = if (lastAt > 0L) {
                "Last synced ${formatSyncTime(lastAt)}."
            } else {
                "Not synced yet — tap Sync now to sync these settings with the cloud."
            }
        }
    }

    private suspend fun lastSyncText(): String {
        val lastAt = withContext(Dispatchers.IO) { repository.syncLastAtMs() }
        _settingsSyncLastAtMs.value = lastAt
        return if (lastAt > 0L) "last synced ${formatSyncTime(lastAt)}" else "just now"
    }

    private fun formatSyncTime(lastAtMs: Long): String {
        val formatter = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault())
            .withZone(ZoneId.systemDefault())
        return formatter.format(Instant.ofEpochMilli(lastAtMs))
    }

    private fun setDraft(update: (SecretState) -> SecretState) {
        _secrets.value = update(_secrets.value)
    }

    /** read the flags from the Keystore-backed store, never the values */
    private fun refreshSecretFlags() {
        viewModelScope.launch {
            val flags = withContext(Dispatchers.IO) {
                SecretState(
                    hasNeonUrl = !repository.neonUrl.isNullOrBlank(),
                    hasTelegramBotToken = !repository.telegramBotToken.isNullOrBlank(),
                    hasTelegramChannel = !repository.telegramChannel.isNullOrBlank(),
                    hasImgbbApiKey = !repository.imgbbApiKey.isNullOrBlank(),
                    hasPixvidApiKey = !repository.pixvidApiKey.isNullOrBlank(),
                    hasFilemoonApiKey = !repository.filemoonApiKey.isNullOrBlank(),
                    hasUdropKey1 = !repository.udropKey1.isNullOrBlank(),
                    hasUdropKey2 = !repository.udropKey2.isNullOrBlank(),
                    hasTeraboxCookie = !repository.teraboxCookie.isNullOrBlank(),
                    hasTeraboxJsToken = !repository.teraboxJsToken.isNullOrBlank(),
                    hasCookieSyncKey = !repository.cookieSyncKey.isNullOrBlank(),
                )
            }
            _secrets.value = _secrets.value.copy(
                hasNeonUrl = flags.hasNeonUrl,
                hasTelegramBotToken = flags.hasTelegramBotToken,
                hasTelegramChannel = flags.hasTelegramChannel,
                hasImgbbApiKey = flags.hasImgbbApiKey,
                hasPixvidApiKey = flags.hasPixvidApiKey,
                hasFilemoonApiKey = flags.hasFilemoonApiKey,
                hasUdropKey1 = flags.hasUdropKey1,
                hasUdropKey2 = flags.hasUdropKey2,
                hasTeraboxCookie = flags.hasTeraboxCookie,
                hasTeraboxJsToken = flags.hasTeraboxJsToken,
                hasCookieSyncKey = flags.hasCookieSyncKey,
            )
        }
    }
}
