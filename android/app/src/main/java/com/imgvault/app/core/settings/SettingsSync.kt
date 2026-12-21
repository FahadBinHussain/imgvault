package com.imgvault.app.core.settings

import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asTextOrEmpty
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient

/**
 * Cloud sync for Settings — the Android side of the extension's
 * `public.settings` row (id `'config'`), the same row the extension
 * reads and writes (`saveUserSettingsNeon` / `getUserSettingsNeon`
 * in `nextgen-extension/src/utils/storage.js`).
 *
 * The shape is the web's shape too (`web/src/app/api/config/route.js`
 * + `web/src/db/schema.js`): the 10 table-backed fields of
 * `packages/shared/settingsSchema.js` plus `updated_at`. The web's
 * `/api/config` route itself is NOT used — it needs a NextAuth
 * session, which the app has no route to — and neither is
 * `user_configs.app_settings` (per-user, NextAuth id). Direct Neon
 * SQL over the user's own connection string is the only shape the
 * app can reach, and it is the shape the extension already uses.
 *
 * Local-only, never synced (the schema marks them `table: null`):
 * the Neon connection string itself and the TeraBox cookie — the
 * extension's Neon read does not return the cookie either. Firebase
 * config is N/A by design.
 *
 * Sync is EXPLICIT and VISIBLE, never silent: the user taps Sync in
 * Settings. Nothing here ever overwrites a side that changed:
 * - only the cloud changed → pull it in,
 * - only the phone changed → push it up,
 * - both changed → CONFLICT: fail loudly, name the fields, and let
 *   the user pick "Keep mine" or "Use cloud". Never auto-merge keys.
 * - first sync (no baseline yet) → fill-empty merge, the extension's
 *   own rule: a blank field takes the other side's value, and a
 *   field both sides set to different values is a conflict. A value
 *   equal to the schema default counts as UNSET for this merge —
 *   the code default is not a choice the user made, so a real choice
 *   on the other side wins instead of false-conflicting.
 *
 * Change detection is per-field SHA-256 hashes of the values — the
 * baseline stored on the phone holds HASHES only, never a secret.
 * A stored hash that contains a secret value is a bug.
 */
data class CloudSettings(
    val pixvidApiKey: String = "",
    val imgbbApiKey: String = "",
    val filemoonApiKey: String = "",
    val udropKey1: String = "",
    val udropKey2: String = "",
    val telegramBotToken: String = "",
    val telegramChannel: String = "",
    val defaultGallerySource: String = AppSettings.DEFAULT_GALLERY_SOURCE,
    val defaultVideoSource: String = AppSettings.DEFAULT_VIDEO_SOURCE,
    val default3DSource: String = AppSettings.DEFAULT_3D_SOURCE,
    /** the cloud row's `updated_at`, as Neon returned it — compared as text, never parsed. */
    val updatedAt: String = "",
) {
    /** the 10 synced fields in fixed order: key to value. */
    fun fieldValues(): Map<String, String> = linkedMapOf(
        "pixvidApiKey" to pixvidApiKey,
        "imgbbApiKey" to imgbbApiKey,
        "filemoonApiKey" to filemoonApiKey,
        "udropKey1" to udropKey1,
        "udropKey2" to udropKey2,
        "telegramBotToken" to telegramBotToken,
        "telegramChannel" to telegramChannel,
        "defaultGallerySource" to defaultGallerySource,
        "defaultVideoSource" to defaultVideoSource,
        "default3DSource" to default3DSource,
    )

    companion object {
        /** key to (Neon column, schema default) — the sync field list. */
        val FIELDS: List<Triple<String, String, String>> = listOf(
            Triple("pixvidApiKey", "pixvid_api_key", ""),
            Triple("imgbbApiKey", "imgbb_api_key", ""),
            Triple("filemoonApiKey", "filemoon_api_key", ""),
            Triple("udropKey1", "udrop_key1", ""),
            Triple("udropKey2", "udrop_key2", ""),
            Triple("telegramBotToken", "telegram_bot_token", ""),
            Triple("telegramChannel", "telegram_channel", ""),
            Triple("defaultGallerySource", "default_gallery_source", AppSettings.DEFAULT_GALLERY_SOURCE),
            Triple("defaultVideoSource", "default_video_source", AppSettings.DEFAULT_VIDEO_SOURCE),
            Triple("default3DSource", "default_3d_source", AppSettings.DEFAULT_3D_SOURCE),
        )

        val FIELD_KEYS: List<String> get() = FIELDS.map { it.first }

        fun defaultFor(key: String): String =
            FIELDS.firstOrNull { it.first == key }?.third.orEmpty()

        fun fromRow(row: Map<String, JsonElement>): CloudSettings {
            fun cell(column: String): String = row[column].asTextOrEmpty()
            return CloudSettings(
                pixvidApiKey = cell("pixvid_api_key"),
                imgbbApiKey = cell("imgbb_api_key"),
                filemoonApiKey = cell("filemoon_api_key"),
                udropKey1 = cell("udrop_key1"),
                udropKey2 = cell("udrop_key2"),
                telegramBotToken = cell("telegram_bot_token"),
                telegramChannel = cell("telegram_channel"),
                defaultGallerySource = cell("default_gallery_source").ifEmpty { AppSettings.DEFAULT_GALLERY_SOURCE },
                defaultVideoSource = cell("default_video_source").ifEmpty { AppSettings.DEFAULT_VIDEO_SOURCE },
                default3DSource = cell("default_3d_source").ifEmpty { AppSettings.DEFAULT_3D_SOURCE },
                updatedAt = cell("updated_at"),
            )
        }
    }
}

/** SHA-256 hex of one field value — the baseline stores these, never the value. */
fun hashFieldValue(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/** per-field hashes of a snapshot, for baseline comparison. */
fun snapshotHashes(settings: CloudSettings): Map<String, String> =
    settings.fieldValues().mapValues { hashFieldValue(it.value) }

/**
 * What the last successful sync agreed on: per-field hashes of the
 * local snapshot and of the cloud snapshot, plus the cloud row's
 * `updated_at` at that moment. Stored in DataStore as one string
 * ([encodeBaseline]); a corrupt stored value decodes to null and the
 * next sync falls back to the first-sync merge — which never
 * overwrites a set value, so the fallback is still safe.
 */
data class SyncBaseline(
    val localHashes: Map<String, String> = emptyMap(),
    val cloudHashes: Map<String, String> = emptyMap(),
    val cloudUpdatedAt: String = "",
) {
    companion object {
        fun encode(baseline: SyncBaseline): String =
            CloudSettings.FIELD_KEYS.joinToString("\n") { key ->
                "$key=${baseline.localHashes[key].orEmpty()},${baseline.cloudHashes[key].orEmpty()}"
            } + "\nupdatedAt=${baseline.cloudUpdatedAt}"

        fun decode(encoded: String?): SyncBaseline? {
            if (encoded.isNullOrBlank()) return null
            val local = mutableMapOf<String, String>()
            val cloud = mutableMapOf<String, String>()
            var updatedAt = ""
            var sawAny = false
            for (line in encoded.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val eq = trimmed.indexOf('=')
                if (eq < 1) return null
                val key = trimmed.substring(0, eq)
                val rest = trimmed.substring(eq + 1)
                if (key == "updatedAt") {
                    updatedAt = rest
                    sawAny = true
                } else if (key in CloudSettings.FIELD_KEYS) {
                    val parts = rest.split(",")
                    if (parts.size != 2) return null
                    local[key] = parts[0]
                    cloud[key] = parts[1]
                    sawAny = true
                }
            }
            return if (sawAny) SyncBaseline(local, cloud, updatedAt) else null
        }
    }
}

/** what a sync run decided — a conflict is a result, never a throw, so the UI can offer the pick. */
sealed interface SettingsSyncPlan {
    data object UpToDate : SettingsSyncPlan
    data class Pull(val cloud: CloudSettings) : SettingsSyncPlan
    data class Push(val local: CloudSettings) : SettingsSyncPlan
    data class Merge(val merged: CloudSettings) : SettingsSyncPlan
    data class Conflict(val fields: List<String>, val local: CloudSettings, val cloud: CloudSettings) : SettingsSyncPlan
}

/**
 * The pure decision: given the local snapshot, the cloud row (null
 * when the row does not exist yet) and the last-agreed baseline,
 * say what the sync must do. No network, no Android — the unit
 * tests pin every branch.
 */
fun planSettingsSync(
    local: CloudSettings,
    cloud: CloudSettings?,
    baseline: SyncBaseline?,
): SettingsSyncPlan {
    if (cloud == null) return SettingsSyncPlan.Push(local)
    val localHashes = snapshotHashes(local)
    val cloudHashes = snapshotHashes(cloud)
    if (baseline == null) {
        // First sync: fill-empty merge. A field both sides set to
        // different values is a conflict — a blank, or a bare schema
        // default the user never chose, is not a choice and loses.
        val merged = mutableMapOf<String, String>()
        val conflicts = mutableListOf<String>()
        for ((key, _, default) in CloudSettings.FIELDS) {
            val localValue = local.fieldValues()[key].orEmpty()
            val cloudValue = cloud.fieldValues()[key].orEmpty()
            val localSet = localValue.isNotEmpty() && localValue != default
            val cloudSet = cloudValue.isNotEmpty() && cloudValue != default
            when {
                localSet && cloudSet && localValue != cloudValue -> conflicts += key
                cloudSet -> merged[key] = cloudValue
                localSet -> merged[key] = localValue
                localValue.isNotEmpty() -> merged[key] = localValue
                else -> merged[key] = cloudValue
            }
        }
        if (conflicts.isNotEmpty()) return SettingsSyncPlan.Conflict(conflicts, local, cloud)
        return SettingsSyncPlan.Merge(
            CloudSettings(
                pixvidApiKey = merged["pixvidApiKey"].orEmpty(),
                imgbbApiKey = merged["imgbbApiKey"].orEmpty(),
                filemoonApiKey = merged["filemoonApiKey"].orEmpty(),
                udropKey1 = merged["udropKey1"].orEmpty(),
                udropKey2 = merged["udropKey2"].orEmpty(),
                telegramBotToken = merged["telegramBotToken"].orEmpty(),
                telegramChannel = merged["telegramChannel"].orEmpty(),
                defaultGallerySource = merged["defaultGallerySource"].orEmpty()
                    .ifEmpty { AppSettings.DEFAULT_GALLERY_SOURCE },
                defaultVideoSource = merged["defaultVideoSource"].orEmpty()
                    .ifEmpty { AppSettings.DEFAULT_VIDEO_SOURCE },
                default3DSource = merged["default3DSource"].orEmpty()
                    .ifEmpty { AppSettings.DEFAULT_3D_SOURCE },
                updatedAt = cloud.updatedAt,
            ),
        )
    }
    val localChanged = localHashes != baseline.localHashes
    val cloudChanged = cloudHashes != baseline.cloudHashes
    return when {
        !localChanged && !cloudChanged -> SettingsSyncPlan.UpToDate
        !localChanged -> SettingsSyncPlan.Pull(cloud)
        !cloudChanged -> SettingsSyncPlan.Push(local)
        else -> {
            // Both sides moved: only the fields BOTH touched conflict.
            // A field one side alone changed is not a conflict — but
            // the resolution is wholesale (keep mine / use cloud), so
            // the plan names exactly the both-touched fields.
            val fields = CloudSettings.FIELD_KEYS.filter { key ->
                localHashes[key] != baseline.localHashes[key] &&
                    cloudHashes[key] != baseline.cloudHashes[key]
            }
            SettingsSyncPlan.Conflict(fields, local, cloud)
        }
    }
}

/**
 * Fill-empty merge for [SettingsSync.pullMissing]: a field blank on
 * the phone takes the cloud value; a field the phone has set is
 * NEVER overwritten. Returns the merged snapshot + the field keys
 * that were filled. Pure — tests pin it.
 */
fun fillEmptySnapshot(local: CloudSettings, cloud: CloudSettings): Pair<CloudSettings, List<String>> {
    val merged = mutableMapOf<String, String>()
    val filled = mutableListOf<String>()
    for ((key, _, _) in CloudSettings.FIELDS) {
        val localValue = local.fieldValues()[key].orEmpty()
        val cloudValue = cloud.fieldValues()[key].orEmpty()
        if (localValue.isBlank() && cloudValue.isNotBlank()) {
            merged[key] = cloudValue
            filled += key
        } else {
            merged[key] = localValue
        }
    }
    return CloudSettings(
        pixvidApiKey = merged["pixvidApiKey"].orEmpty(),
        imgbbApiKey = merged["imgbbApiKey"].orEmpty(),
        filemoonApiKey = merged["filemoonApiKey"].orEmpty(),
        udropKey1 = merged["udropKey1"].orEmpty(),
        udropKey2 = merged["udropKey2"].orEmpty(),
        telegramBotToken = merged["telegramBotToken"].orEmpty(),
        telegramChannel = merged["telegramChannel"].orEmpty(),
        defaultGallerySource = merged["defaultGallerySource"].orEmpty()
            .ifEmpty { AppSettings.DEFAULT_GALLERY_SOURCE },
        defaultVideoSource = merged["defaultVideoSource"].orEmpty()
            .ifEmpty { AppSettings.DEFAULT_VIDEO_SOURCE },
        default3DSource = merged["default3DSource"].orEmpty()
            .ifEmpty { AppSettings.DEFAULT_3D_SOURCE },
        updatedAt = cloud.updatedAt,
    ) to filled
}

/** the outcome of an explicit sync run, for the status line. */
sealed interface SettingsSyncResult {
    data object UpToDate : SettingsSyncResult
    data object Pushed : SettingsSyncResult
    data object Pulled : SettingsSyncResult
    data object Merged : SettingsSyncResult
    data class Conflict(val fields: List<String>) : SettingsSyncResult
    /** Neon is not configured — sync cannot run, and that is not an error. */
    data object NoNeon : SettingsSyncResult
}

/**
 * Settings cloud sync over the user's own Neon database.
 *
 * The Neon failure modes are loud: an unreachable database or a
 * failed query throws (the caller shows the reason). The quiet
 * cases are only "no Neon configured" ([SettingsSyncResult.NoNeon])
 * and "no cloud row yet" (a first push creates it).
 */
class SettingsSync(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    /**
     * The conflict the last sync stopped at, if any — the user picks
     * "Keep mine" or "Use cloud" in Settings, and
     * [resolveLastConflict] applies that pick. Held in memory only:
     * a conflict is a decision the user makes now, not state that
     * survives a restart (a fresh sync re-derives it).
     */
    @Volatile
    private var lastConflict: SettingsSyncPlan.Conflict? = null
    /**
     * One explicit sync run. Reads both sides, plans, then applies
     * the plan — pull, push, merge, or stop at a conflict. Records
     * the new baseline only after the apply landed, from fresh
     * reads, so a half-applied sync can never claim to agree.
     */
    suspend fun sync(): SettingsSyncResult = withContext(Dispatchers.IO) {
        val connectionString = settings.neonUrl?.trim().orEmpty()
        if (connectionString.isEmpty()) return@withContext SettingsSyncResult.NoNeon
        val local = settings.cloudSnapshot()
        val cloud = fetchCloudSettings(connectionString)
        val baseline = settings.syncBaseline()
        when (val plan = planSettingsSync(local, cloud, baseline)) {
            is SettingsSyncPlan.UpToDate -> {
                settings.setSyncLastAtMs(nowMs())
                SettingsSyncResult.UpToDate
            }
            is SettingsSyncPlan.Pull -> {
                settings.applyCloudSettings(plan.cloud)
                recordBaselineAfterApply(connectionString, plan.cloud)
                SettingsSyncResult.Pulled
            }
            is SettingsSyncPlan.Push -> {
                pushSettings(connectionString, plan.local)
                recordBaselineAfterApply(connectionString, null)
                SettingsSyncResult.Pushed
            }
            is SettingsSyncPlan.Merge -> {
                settings.applyCloudSettings(plan.merged)
                pushSettings(connectionString, plan.merged)
                recordBaselineAfterApply(connectionString, null)
                SettingsSyncResult.Merged
            }
            is SettingsSyncPlan.Conflict -> {
                lastConflict = plan
                SettingsSyncResult.Conflict(plan.fields)
            }
        }
    }

    /**
     * Resolve the conflict the last sync stopped at, with the user's
     * explicit pick. Nothing to resolve (no conflict pending) is a
     * loud no-op failure, never a silent sync — the button that calls
     * this only shows while a conflict is pending.
     */
    suspend fun resolveLastConflict(keepLocal: Boolean): SettingsSyncResult {
        val conflict = lastConflict
            ?: throw IllegalStateException(
                "No settings conflict is pending — sync again to see whether one appears.",
            )
        val result = resolveConflict(keepLocal, conflict)
        if (result is SettingsSyncResult.Pushed || result is SettingsSyncResult.Pulled) {
            lastConflict = null
        }
        return result
    }

    /**
     * Resolve a conflict the user has seen: keep the phone's values
     * (push, the cloud row is overwritten) or take the cloud's
     * (pull, the phone's values are overwritten). Either way the
     * choice is explicit — this never runs on its own.
     */
    suspend fun resolveConflict(keepLocal: Boolean, conflict: SettingsSyncPlan.Conflict): SettingsSyncResult =
        withContext(Dispatchers.IO) {
            val connectionString = settings.neonUrl?.trim().orEmpty()
            if (connectionString.isEmpty()) return@withContext SettingsSyncResult.NoNeon
            if (keepLocal) {
                pushSettings(connectionString, conflict.local)
                recordBaselineAfterApply(connectionString, null)
                SettingsSyncResult.Pushed
            } else {
                settings.applyCloudSettings(conflict.cloud)
                recordBaselineAfterApply(connectionString, conflict.cloud)
                SettingsSyncResult.Pulled
            }
        }

    /**
     * Labelled 2nd method for a missing secret (1.0.86): pull the
     * cloud row and fill ONLY fields blank on the phone — the
     * extension already wrote the keys there, so a phone that never
     * tapped "Sync now" should not dead-end a trash delete on a
     * missing telegramBotToken. Never overwrites a set field, never
     * pushes, and does not touch the explicit-sync baseline (that
     * stays owned by [sync]). Returns the field keys filled; empty
     * when Neon is unconfigured, no cloud row exists, or nothing
     * was blank. A Neon failure throws — the caller logs it loudly.
     */
    suspend fun pullMissing(): List<String> = withContext(Dispatchers.IO) {
        val connectionString = settings.neonUrl?.trim().orEmpty()
        if (connectionString.isEmpty()) return@withContext emptyList()
        val cloud = fetchCloudSettings(connectionString) ?: return@withContext emptyList()
        val (merged, filled) = fillEmptySnapshot(settings.cloudSnapshot(), cloud)
        if (filled.isNotEmpty()) settings.applyCloudSettings(merged)
        filled
    }

    /** the cloud row, or null when the row does not exist yet. */
    suspend fun fetchCloudSettings(connectionString: String): CloudSettings? =
        withContext(Dispatchers.IO) {
            val rows = NeonClient(connectionString, http).query(SELECT_SQL)
            rows.firstOrNull()?.let { CloudSettings.fromRow(it) }
        }

    /** write the snapshot to the cloud row (insert or upsert), then re-read it. */
    suspend fun pushSettings(connectionString: String, snapshot: CloudSettings) {
        withContext(Dispatchers.IO) {
            val params = snapshot.fieldValues().values.map { JsonPrimitive(it) }
            NeonClient(connectionString, http).query(UPSERT_SQL, params)
        }
    }

    private suspend fun recordBaselineAfterApply(connectionString: String, knownCloud: CloudSettings?) {
        val freshLocal = settings.cloudSnapshot()
        val freshCloud = knownCloud ?: fetchCloudSettings(connectionString)
        val baseline = SyncBaseline(
            localHashes = snapshotHashes(freshLocal),
            cloudHashes = freshCloud?.let { snapshotHashes(it) } ?: emptyMap(),
            cloudUpdatedAt = freshCloud?.updatedAt.orEmpty(),
        )
        settings.setSyncBaseline(baseline)
        settings.setSyncLastAtMs(nowMs())
    }

    companion object {
        const val SELECT_SQL =
            "select pixvid_api_key, imgbb_api_key, filemoon_api_key, udrop_key1, udrop_key2, " +
                "telegram_bot_token, telegram_channel, default_gallery_source, default_video_source, " +
                "default_3d_source, updated_at from public.settings where id = 'config' limit 1"

        const val UPSERT_SQL =
            "insert into public.settings (id, pixvid_api_key, imgbb_api_key, filemoon_api_key, " +
                "udrop_key1, udrop_key2, telegram_bot_token, telegram_channel, " +
                "default_gallery_source, default_video_source, default_3d_source, updated_at) " +
                "values ('config', \$1, \$2, \$3, \$4, \$5, \$6, \$7, \$8, \$9, \$10, now()) " +
                "on conflict (id) do update set " +
                "pixvid_api_key = excluded.pixvid_api_key, " +
                "imgbb_api_key = excluded.imgbb_api_key, " +
                "filemoon_api_key = excluded.filemoon_api_key, " +
                "udrop_key1 = excluded.udrop_key1, " +
                "udrop_key2 = excluded.udrop_key2, " +
                "telegram_bot_token = excluded.telegram_bot_token, " +
                "telegram_channel = excluded.telegram_channel, " +
                "default_gallery_source = excluded.default_gallery_source, " +
                "default_video_source = excluded.default_video_source, " +
                "default_3d_source = excluded.default_3d_source, " +
                "updated_at = now()"

        fun fromSettings(settings: SettingsRepository, http: OkHttpClient): SettingsSync =
            SettingsSync(settings, http)
    }
}
