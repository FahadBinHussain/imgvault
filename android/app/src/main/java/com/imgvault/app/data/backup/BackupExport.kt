package com.imgvault.app.data.backup

import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.ImgVaultException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

data class BackupExportResult(
    val mediaItems: Int,
    val collections: Int,
    val shareLinks: Int,
    val bytes: Long,
)

fun backupFileName(nowMs: Long = System.currentTimeMillis()): String {
    val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(nowMs))
    return "imgvault-backup-$stamp.json"
}

private val BACKUP_SECRET_KEYS = setOf(
    "ai",
    "token",
    "deleteurl",
    "imgbbdeleteurl",
    "pixviddeleteurl",
    "messageid",
    "telegrammessageid",
    "fileid",
    "fsid",
    "teraboxfsid",
    "encryptedmetadata",
    "encryptedbloburl",
    "encryptedblobfileid",
    "encryptedblobmessageid",
    "encryptedfilename",
    "encryptedmimetype",
    "secretvaultconfig",
    "password",
    "passhash",
    "wrappedkey",
    "wrappedmasterkey",
    "salt",
    "kdfsalt",
    "kdfiterations",
    "vaultversion",
    "apikey",
    "cookie",
    "jstoken",
    "bdstoken",
)

private fun backupKeyIsSecret(key: String): Boolean {
    val normalized = key.lowercase().replace("_", "").replace("-", "")
    return normalized in BACKUP_SECRET_KEYS ||
        normalized.startsWith("encrypted") ||
        normalized.endsWith("deleteurl")
}

/**
 * Remove secrets/capabilities recursively from an export value.
 * Host delete URLs, share tokens, vault envelopes and credential
 * fields are capabilities, not library metadata.
 */
fun sanitizeBackupValue(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(
        value.entries
            .filter { (key, _) -> !backupKeyIsSecret(key) }
            .associate { (key, child) -> key to sanitizeBackupValue(child) },
    )
    is JsonArray -> JsonArray(value.map(::sanitizeBackupValue))
    else -> value
}

private val BACKUP_JSON_KEYS = setOf("extra_metadata", "exif_metadata", "tags", "image_data")
private val BACKUP_BOOLEAN_KEYS = setOf("is_video", "is_link")
private val BACKUP_LONG_KEYS = setOf(
    "file_size",
    "width",
    "height",
    "internal_added_timestamp",
    "spz_file_size",
    "texture_file_size",
)
private val BACKUP_DOUBLE_KEYS = setOf("duration")

/** Neon raw-text cells back into JSON values, like the extension export's parsed data */
fun backupCellValue(key: String, value: JsonElement): JsonElement {
    val primitive = value as? JsonPrimitive ?: return sanitizeBackupValue(value)
    if (primitive.isString.not()) return primitive
    val text = primitive.content
    return when {
        key in BACKUP_JSON_KEYS && text.isNotBlank() -> {
            val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            if (parsed == null) JsonPrimitive(text) else sanitizeBackupValue(parsed)
        }
        key in BACKUP_BOOLEAN_KEYS && text in setOf("t", "f", "true", "false") ->
            JsonPrimitive(text == "t" || text == "true")
        key in BACKUP_LONG_KEYS -> text.toLongOrNull()?.let { JsonPrimitive(it) } ?: primitive
        key in BACKUP_DOUBLE_KEYS -> text.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: primitive
        else -> primitive
    }
}

/** system rows (vault config) never export, whatever they carry */
fun isBackupSystemRow(row: JsonObject): Boolean {
    val id = (row["id"] as? JsonPrimitive)?.content.orEmpty()
    if (id.startsWith("__imgvault_")) return true
    val extraText = (row["extra_metadata"] as? JsonPrimitive)?.content.orEmpty()
    return extraText.contains("secretVaultConfig")
}

fun sanitizeBackupRow(row: JsonObject): JsonObject =
    JsonObject(
        row.entries
            .filter { (key, _) -> !backupKeyIsSecret(key) }
            .associate { (key, value) -> key to backupCellValue(key, value) },
    )

private fun backupCollection(
    path: String,
    rows: List<JsonObject>,
): JsonObject = buildJsonObject {
    put("path", path)
    put("documentCount", rows.size)
    put(
        "documents",
        JsonArray(
            rows.map { row ->
                val clean = sanitizeBackupRow(row)
                buildJsonObject {
                    put("id", clean["id"] ?: JsonNull)
                    put("path", "$path/${(clean["id"] as? JsonPrimitive)?.content.orEmpty()}")
                    put("data", clean)
                    put("subcollections", JsonArray(emptyList()))
                }
            },
        ),
    )
}

/**
 * The Android analogue of the extension's full Firestore export:
 * same envelope (`backupVersion`, `source`, timestamps,
 * `rootCollectionsAttempted`, `collections`, `errors`), Neon
 * tables as the collections. Settings/accounts/sessions are
 * named as excluded because they hold secrets; share-link tokens
 * and vault envelopes are stripped from the rows that do export.
 */
fun buildBackupExport(
    mediaItems: List<JsonObject>,
    collections: List<JsonObject>,
    shareLinks: List<JsonObject>,
    startedAt: String,
    exportedAt: String,
): JsonObject = buildJsonObject {
    put("backupVersion", 1)
    put("source", "neon-android")
    put("exportedAt", exportedAt)
    put("startedAt", startedAt)
    put(
        "rootCollectionsAttempted",
        JsonArray(
            listOf("media_items", "collections", "share_links").map { JsonPrimitive(it) },
        ),
    )
    put(
        "excluded",
        JsonArray(
            listOf(
                "settings (host API keys and tokens)",
                "accounts (sign-in data)",
                "sessions (sign-in data)",
                "users (account identity)",
                "share link tokens",
                "vault encrypted metadata and blob references",
                "host delete URLs and host file/message ids",
            ).map { JsonPrimitive(it) },
        ),
    )
    put(
        "collections",
        JsonArray(
            listOf(
                backupCollection(
                    "media_items",
                    mediaItems.filterNot(::isBackupSystemRow),
                ),
                backupCollection("collections", collections),
                backupCollection("share_links", shareLinks),
            ),
        ),
    )
    put("errors", JsonArray(emptyList()))
}

class BackupExportRepository(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
) {
    private fun client(): NeonClient {
        val connectionString = settings.neonUrl
            ?: throw ImgVaultException(
                "No Neon database is configured yet. Add your Neon connection string in Settings.",
            )
        return NeonClient(connectionString, http)
    }

    suspend fun exportTo(output: OutputStream): BackupExportResult = withContext(Dispatchers.IO) {
        val startedAt = Instant.now().toString()
        val mediaItems = queryTable(
            "media_items",
            "select * from public.media_items " +
                "where left(id, 11) <> '__imgvault_' " +
                "and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig' " +
                "order by internal_added_timestamp desc",
        )
        val collections = queryTable(
            "collections",
            "select * from public.collections order by created_at asc",
        )
        val shareLinks = queryTable(
            "share_links",
            "select id, image_id, image_data, created_at, updated_at, revoked_at " +
                "from public.share_links order by updated_at desc",
        )
        val payload = buildBackupExport(
            mediaItems = mediaItems,
            collections = collections,
            shareLinks = shareLinks,
            startedAt = startedAt,
            exportedAt = Instant.now().toString(),
        )
        val bytes = Json { prettyPrint = true }
            .encodeToString(JsonObject.serializer(), payload)
            .toByteArray(Charsets.UTF_8)
        output.use { it.write(bytes) }
        BackupExportResult(
            mediaItems = mediaItems.count { !isBackupSystemRow(it) },
            collections = collections.size,
            shareLinks = shareLinks.size,
            bytes = bytes.size.toLong(),
        )
    }

    private suspend fun queryTable(name: String, sql: String): List<JsonObject> =
        try {
            client().query(sql).map { JsonObject(it) }
        } catch (error: Exception) {
            throw ImgVaultException(
                "Backup export failed reading $name: ${error.message ?: error::class.java.simpleName}. " +
                    "No complete backup was written.",
                error,
            )
        }
}
