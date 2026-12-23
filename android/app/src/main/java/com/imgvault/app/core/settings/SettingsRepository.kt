package com.imgvault.app.core.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.imgvault.app.core.security.SecureStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "imgvault_settings",
)

/** the non-secret settings */
data class AppSettings(
    val defaultGallerySource: String = DEFAULT_GALLERY_SOURCE,
    val defaultVideoSource: String = DEFAULT_VIDEO_SOURCE,
    val default3DSource: String = DEFAULT_3D_SOURCE,
    val sortOrder: String = SORT_NEWEST,
    val updateCheckEnabled: Boolean = true,
    /**
     * Pinch density of the justified grid (parity #21) — ONE value:
     * gallery and vault draw the same grid, so they share the density
     * the same way they share the geometry. 1f ≈ three photos per row.
     */
    val gridDensity: Float = GRID_DENSITY_DEFAULT,
    /**
     * Feed layout (parity #19): justified grid (default) or list
     * rows. ONE value for gallery + vault, like the density —
     * both draw the same feed, so both remember the same shape.
     */
    val feedLayout: String = FEED_LAYOUT_GRID,
    /** POST_NOTIFICATIONS was asked once in context; denial never nags (parity #42) */
    val notificationPermissionAsked: Boolean = false,
    /**
     * Selected app theme (1.0.90): "imgvault" (brand, default) or a
     * daisyUI theme id. Stored raw; ui/theme normalizes on apply, so
     * an id this build does not know reads as the brand, never a crash.
     */
    val themeId: String = THEME_IMGVAULT,
) {
    companion object {
        const val DEFAULT_GALLERY_SOURCE = "imgbb"
        const val DEFAULT_VIDEO_SOURCE = "filemoon"
        /** the 3D default from the shared schema — the app has no 3D viewer yet, so nothing reads it; it is stored + synced so a value set in the extension is never clobbered by an Android push. */
        const val DEFAULT_3D_SOURCE = "udrop"
        const val SORT_NEWEST = "newest"
        const val SORT_OLDEST = "oldest"
        const val SORT_TITLE_ASC = "title-asc"
        const val SORT_TITLE_DESC = "title-desc"
        const val SORT_SIZE_DESC = "size-desc"
        const val SORT_SIZE_ASC = "size-asc"
        const val SORT_KIND = "kind"

        /**
         * The single stored value from 1.0.52 and earlier — one title
         * order, no direction. It reads as title A–Z now; nothing ever
         * writes it again.
         */
        const val SORT_TITLE = "title"

        val SORT_ORDERS = listOf(
            SORT_NEWEST,
            SORT_OLDEST,
            SORT_TITLE_ASC,
            SORT_TITLE_DESC,
            SORT_SIZE_DESC,
            SORT_SIZE_ASC,
            SORT_KIND,
        )

        /** the extension's SORT_OPTIONS labels, same values, same words */
        val SORT_LABELS = mapOf(
            SORT_NEWEST to "Newest added",
            SORT_OLDEST to "Oldest added",
            SORT_TITLE_ASC to "Title A-Z",
            SORT_TITLE_DESC to "Title Z-A",
            SORT_SIZE_DESC to "Largest file",
            SORT_SIZE_ASC to "Smallest file",
            SORT_KIND to "Media type",
        )

        fun sortLabel(order: String): String = SORT_LABELS[order] ?: SORT_LABELS[SORT_NEWEST].orEmpty()

        /**
         * A stored sort value, read back as a valid one: the legacy
         * `"title"` becomes title A–Z, anything the app never wrote
         * becomes newest (the extension's default branch). Only the
         * read path normalizes — [GalleryViewModel.setSortOrder] still
         * rejects an unknown value loudly instead of writing it.
         */
        fun normalizeSortOrder(value: String): String = when (value) {
            SORT_TITLE -> SORT_TITLE_ASC
            in SORT_ORDERS -> value
            else -> SORT_NEWEST
        }

        /** pinch density bounds — about five photos per row out, two in */
        const val GRID_DENSITY_MIN = 0.55f
        const val GRID_DENSITY_MAX = 1.8f
        const val GRID_DENSITY_DEFAULT = 1f

        /** the grid's base photos-per-row at density 1 */
        const val GRID_BASE_COLUMNS = 3

        /**
         * A stored density, read back as a valid one: unparsable,
         * NaN/infinite or never-written reads as the default; a real
         * value clamps into the pinch bounds. Only the read path
         * normalizes — the write path stores what the pinch produced,
         * already clamped by the grid.
         */
        fun normalizeGridDensity(value: Float?): Float =
            if (value == null || value.isNaN() || value.isInfinite()) {
                GRID_DENSITY_DEFAULT
            } else {
                value.coerceIn(GRID_DENSITY_MIN, GRID_DENSITY_MAX)
            }

        /** brand theme id — must match ui/theme THEME_ID_IMGVAULT (pinned by test) */
        const val THEME_IMGVAULT = "imgvault"

        const val FEED_LAYOUT_GRID = "grid"
        const val FEED_LAYOUT_LIST = "list"
        val FEED_LAYOUTS = listOf(FEED_LAYOUT_GRID, FEED_LAYOUT_LIST)

        /** a stored layout, read back valid: only "list" is list */
        fun normalizeFeedLayout(value: String?): String =
            if (value?.trim()?.lowercase() == FEED_LAYOUT_LIST) {
                FEED_LAYOUT_LIST
            } else {
                FEED_LAYOUT_GRID
            }

        /** photos per row a density asks for — the grid's own mapping */
        fun gridColumnsFor(density: Float): Int =
            (GRID_BASE_COLUMNS / normalizeGridDensity(density))
                .let { kotlin.math.round(it).toInt() }
                .coerceIn(2, 5)
    }
}

/**
 * Settings: the plain ones in DataStore, the secrets in the Keystore-backed
 * [SecureStore].
 *
 * Nothing here is ever a fallback for a missing value — a missing Neon URL
 * means "not configured yet", and the UI says so instead of pretending.
 */
class SettingsRepository(
    private val context: Context,
    private val secureStore: SecureStore,
) {
    val settings: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            defaultGallerySource = prefs[KEY_GALLERY_SOURCE] ?: AppSettings.DEFAULT_GALLERY_SOURCE,
            defaultVideoSource = prefs[KEY_VIDEO_SOURCE] ?: AppSettings.DEFAULT_VIDEO_SOURCE,
            default3DSource = prefs[KEY_3D_SOURCE] ?: AppSettings.DEFAULT_3D_SOURCE,
            sortOrder = AppSettings.normalizeSortOrder(prefs[KEY_SORT_ORDER] ?: AppSettings.SORT_NEWEST),
            updateCheckEnabled = (prefs[KEY_UPDATE_CHECK] ?: "true").toBoolean(),
            gridDensity = AppSettings.normalizeGridDensity(
                prefs[KEY_GRID_DENSITY]?.toFloatOrNull(),
            ),
            feedLayout = AppSettings.normalizeFeedLayout(prefs[KEY_FEED_LAYOUT]),
            notificationPermissionAsked = (prefs[KEY_NOTIFICATION_PERMISSION_ASKED] ?: "false").toBoolean(),
            themeId = prefs[KEY_THEME_ID] ?: AppSettings.THEME_IMGVAULT,
        )
    }

    suspend fun setDefaultGallerySource(value: String) {
        context.settingsDataStore.edit { it[KEY_GALLERY_SOURCE] = value }
    }

    suspend fun setDefaultVideoSource(value: String) {
        context.settingsDataStore.edit { it[KEY_VIDEO_SOURCE] = value }
    }

    suspend fun setDefault3DSource(value: String) {
        context.settingsDataStore.edit { it[KEY_3D_SOURCE] = value }
    }

    suspend fun setSortOrder(value: String) {
        context.settingsDataStore.edit { it[KEY_SORT_ORDER] = value }
    }

    suspend fun setUpdateCheckEnabled(value: Boolean) {
        context.settingsDataStore.edit { it[KEY_UPDATE_CHECK] = value.toString() }
    }

    /** remember the pinch density, so the next launch opens at the same size */
    suspend fun setGridDensity(value: Float) {
        context.settingsDataStore.edit {
            it[KEY_GRID_DENSITY] = AppSettings.normalizeGridDensity(value).toString()
        }
    }

    /** remember grid vs list, so the next launch opens the same way */
    suspend fun setFeedLayout(value: String) {
        require(value in AppSettings.FEED_LAYOUTS) { "unknown feed layout: $value" }
        context.settingsDataStore.edit { it[KEY_FEED_LAYOUT] = value }
    }

    /** remember the picked theme; applied live by the settings flow collector */
    suspend fun setThemeId(value: String) {
        context.settingsDataStore.edit { it[KEY_THEME_ID] = value }
    }

    suspend fun setNotificationPermissionAsked(value: Boolean) {
        context.settingsDataStore.edit {
            it[KEY_NOTIFICATION_PERMISSION_ASKED] = value.toString()
        }
    }

    /** the current settings, read once (a suspend read of the DataStore) */
    suspend fun current(): AppSettings = settings.first()

    // --- secrets -----------------------------------------------------------

    var neonUrl: String?
        get() = secureStore.get(SecureStore.KEY_NEON_URL)
        set(value) = store(SecureStore.KEY_NEON_URL, value)

    var telegramBotToken: String?
        get() = secureStore.get(SecureStore.KEY_TELEGRAM_BOT_TOKEN)
        set(value) = store(SecureStore.KEY_TELEGRAM_BOT_TOKEN, value)

    var telegramChannel: String?
        get() = secureStore.get(SecureStore.KEY_TELEGRAM_CHANNEL)
        set(value) = store(SecureStore.KEY_TELEGRAM_CHANNEL, value)

    var imgbbApiKey: String?
        get() = secureStore.get(SecureStore.KEY_IMGBB_API_KEY)
        set(value) = store(SecureStore.KEY_IMGBB_API_KEY, value)

    var pixvidApiKey: String?
        get() = secureStore.get(SecureStore.KEY_PIXVID_API_KEY)
        set(value) = store(SecureStore.KEY_PIXVID_API_KEY, value)

    var filemoonApiKey: String?
        get() = secureStore.get(SecureStore.KEY_FILEMOON_API_KEY)
        set(value) = store(SecureStore.KEY_FILEMOON_API_KEY, value)

    var udropKey1: String?
        get() = secureStore.get(SecureStore.KEY_UDROP_KEY1)
        set(value) = store(SecureStore.KEY_UDROP_KEY1, value)

    var udropKey2: String?
        get() = secureStore.get(SecureStore.KEY_UDROP_KEY2)
        set(value) = store(SecureStore.KEY_UDROP_KEY2, value)

    var teraboxCookie: String?
        get() = secureStore.get(SecureStore.KEY_TERABOX_COOKIE)
        set(value) = store(SecureStore.KEY_TERABOX_COOKIE, value)

    /**
     * The jsToken captured from the TeraBox WebView login (1.0.15). The
     * WebView keeps it fresh; TeraBoxClient prefers it over the plain-HTTP
     * scrape, which returns the logged-out landing page on this phone's
     * network. The plain-HTTP scrape stays as the fallback.
     */
    var teraboxJsToken: String?
        get() = secureStore.get(SecureStore.KEY_TERABOX_JS_TOKEN)
        set(value) = store(SecureStore.KEY_TERABOX_JS_TOKEN, value)

    /** millis when [teraboxJsToken] was captured */
    var teraboxJsTokenAtMs: Long
        get() = secureStore.get(SecureStore.KEY_TERABOX_JS_TOKEN_AT)?.toLongOrNull() ?: 0L
        set(value) = store(SecureStore.KEY_TERABOX_JS_TOKEN_AT, value.toString())

    /**
     * The bdstoken scraped from the TeraBox page with the jsToken (1.0.38).
     * Read-only /api/list works with jsToken alone, but write ops
     * (precreate, create) reject calls without bdstoken — errno -6 or
     * 4000023 "need verify". Captured together with the jsToken, so it
     * shares [teraboxJsTokenAtMs] as its age. The dp-logid rides along.
     */
    var teraboxBdstoken: String?
        get() = secureStore.get(SecureStore.KEY_TERABOX_BDSTOKEN)
        set(value) = store(SecureStore.KEY_TERABOX_BDSTOKEN, value)

    var teraboxDpLogid: String?
        get() = secureStore.get(SecureStore.KEY_TERABOX_DP_LOGID)
        set(value) = store(SecureStore.KEY_TERABOX_DP_LOGID, value)

    /** the vault master key, kept in the Keystore-backed store while unlocked */
    var vaultMasterKeyB64: String?
        get() = secureStore.get(SecureStore.KEY_VAULT_MASTER_KEY)
        set(value) = store(SecureStore.KEY_VAULT_MASTER_KEY, value)

    /**
     * The cookie-sync key (1.0.49): 32 random bytes as base64url, shown by
     * the desktop extension. It decrypts the mailbox row — never a cookie
     * itself — and it is stored only in the Keystore-backed store, never
     * logged, never shown back.
     */
    var cookieSyncKey: String?
        get() = secureStore.get(SecureStore.KEY_COOKIE_SYNC_KEY)
        set(value) = store(SecureStore.KEY_COOKIE_SYNC_KEY, value)

    /** the stored vault config (salt, kdfSalt, wrapped master key) */
    var vaultConfigJson: String?
        get() = secureStore.get(SecureStore.KEY_VAULT_CONFIG)
        set(value) = store(SecureStore.KEY_VAULT_CONFIG, value)

    /**
     * WHICH vault configuration the stored master key belongs to.
     *
     * The master key on the phone is only meaningful together with the config
     * it was unwrapped from: change the account, the database or the vault
     * passcode and the old key decrypts nothing. The binding is the config's
     * `passHash` (a hash of the passcode, not the passcode), so a mismatch can
     * be detected WITHOUT ever touching the secret itself.
     */
    var vaultKeyBinding: String?
        get() = secureStore.get(SecureStore.KEY_VAULT_KEY_BINDING)
        set(value) = store(SecureStore.KEY_VAULT_KEY_BINDING, value)

    private fun store(key: String, value: String?) {
        if (value.isNullOrBlank()) {
            secureStore.remove(key)
        } else {
            secureStore.put(key, value)
        }
    }

    // --- cloud sync ----------------------------------------------------------
    //
    // The sync baseline is HASHES only (see SettingsSync.kt) — no secret
    // ever lands in the plain DataStore file.

    /** the 10 table-backed settings as one snapshot, for sync. Secrets are read here, never logged. */
    suspend fun cloudSnapshot(): CloudSettings {
        val plain = current()
        return CloudSettings(
            pixvidApiKey = pixvidApiKey.orEmpty(),
            imgbbApiKey = imgbbApiKey.orEmpty(),
            filemoonApiKey = filemoonApiKey.orEmpty(),
            udropKey1 = udropKey1.orEmpty(),
            udropKey2 = udropKey2.orEmpty(),
            telegramBotToken = telegramBotToken.orEmpty(),
            telegramChannel = telegramChannel.orEmpty(),
            defaultGallerySource = plain.defaultGallerySource,
            defaultVideoSource = plain.defaultVideoSource,
            default3DSource = plain.default3DSource,
        )
    }

    /**
     * Apply a cloud snapshot to the phone. A BLANK cloud secret never
     * clears a stored key — the extension's save merges and never
     * blanks a value on purpose, so a blank here means "the cloud
     * never had it", not "delete yours". The defaults always carry a
     * value, so they apply unconditionally.
     */
    suspend fun applyCloudSettings(cloud: CloudSettings) {
        if (cloud.pixvidApiKey.isNotBlank()) pixvidApiKey = cloud.pixvidApiKey
        if (cloud.imgbbApiKey.isNotBlank()) imgbbApiKey = cloud.imgbbApiKey
        if (cloud.filemoonApiKey.isNotBlank()) filemoonApiKey = cloud.filemoonApiKey
        if (cloud.udropKey1.isNotBlank()) udropKey1 = cloud.udropKey1
        if (cloud.udropKey2.isNotBlank()) udropKey2 = cloud.udropKey2
        if (cloud.telegramBotToken.isNotBlank()) telegramBotToken = cloud.telegramBotToken
        if (cloud.telegramChannel.isNotBlank()) telegramChannel = cloud.telegramChannel
        setDefaultGallerySource(cloud.defaultGallerySource)
        setDefaultVideoSource(cloud.defaultVideoSource)
        setDefault3DSource(cloud.default3DSource)
    }

    suspend fun syncBaseline(): SyncBaseline? =
        SyncBaseline.decode(context.settingsDataStore.data.first()[KEY_SYNC_BASELINE])

    suspend fun setSyncBaseline(baseline: SyncBaseline) {
        context.settingsDataStore.edit { it[KEY_SYNC_BASELINE] = SyncBaseline.encode(baseline) }
    }

    /** millis of the last sync run (any outcome except NoNeon) — shown in Settings, never a secret. */
    suspend fun syncLastAtMs(): Long =
        context.settingsDataStore.data.first()[KEY_SYNC_LAST_AT]?.toLongOrNull() ?: 0L

    suspend fun setSyncLastAtMs(value: Long) {
        context.settingsDataStore.edit { it[KEY_SYNC_LAST_AT] = value.toString() }
    }

    private companion object {
        val KEY_GALLERY_SOURCE = stringPreferencesKey("defaultGallerySource")
        val KEY_VIDEO_SOURCE = stringPreferencesKey("defaultVideoSource")
        val KEY_3D_SOURCE = stringPreferencesKey("default3DSource")
        val KEY_SORT_ORDER = stringPreferencesKey("sortOrder")
        val KEY_UPDATE_CHECK = stringPreferencesKey("updateCheckEnabled")
        val KEY_GRID_DENSITY = stringPreferencesKey("gridDensity")
        val KEY_FEED_LAYOUT = stringPreferencesKey("feedLayout")
        val KEY_NOTIFICATION_PERMISSION_ASKED = stringPreferencesKey("notificationPermissionAsked")
        val KEY_THEME_ID = stringPreferencesKey("themeId")
        val KEY_SYNC_BASELINE = stringPreferencesKey("settingsSyncBaseline")
        val KEY_SYNC_LAST_AT = stringPreferencesKey("settingsSyncLastAtMs")
    }
}
