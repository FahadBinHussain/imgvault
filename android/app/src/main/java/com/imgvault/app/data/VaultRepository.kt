package com.imgvault.app.data

import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.crypto.VaultCrypto
import com.imgvault.app.core.crypto.VaultConfig
import com.imgvault.app.core.crypto.VaultKeyBinding
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asBooleanOrFalse
import com.imgvault.app.core.neon.asJsonListOrEmpty
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asLongOrNull
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.time.isoDayOf
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.tileAspectRatio
import com.imgvault.app.data.model.durationLabelOf
import com.imgvault.app.data.model.toMediaItem
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/** one decrypted vault item */
data class VaultItem(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val hosts: List<String>,
    val raw: MediaItem,
    /**
     * why this item's metadata could not be read (null = it was read).
     *
     * One unreadable item must not take the whole vault down: the item keeps
     * its place in the list and says what is wrong with it.
     */
    val decryptError: String? = null,
    /** the shape of the picture, out of the decrypted metadata */
    val width: Int? = null,
    val height: Int? = null,
    val isVideo: Boolean = false,
    val durationLabel: String = "",
    /** the day the item belongs to in the feed ("2026-11-26") */
    val dayKey: String? = null,
    /**
     * the item's tags, out of the decrypted metadata (parity #22) —
     * empty when the metadata could not be read, never guessed from
     * the blank plaintext columns
     */
    val tags: List<String> = emptyList(),
    /** decrypted kind: image/video/audio/link/scene (parity #26/#27) */
    val kind: String = "image",
    val description: String = "",
    /** decrypted link URL for link items, "" otherwise */
    val linkUrl: String = "",
    val pageTitle: String = "",
    /** sort key: when the row was added (ISO text) */
    val addedTimestamp: String = "",
    val collectionId: String? = null,
) {
    val isAudio: Boolean get() = kind == "audio"
    val isLink: Boolean get() = kind == "link"
    val isScene: Boolean get() = kind == "scene"
    /**
     * The tile's shape — the picture's own, never squashed into a square.
     *
     * A vaulted row keeps its plaintext columns blank, so the size comes from
     * the decrypted metadata; an item that could not be read falls back to a
     * square.
     */
    val aspectRatio: Float
        get() = tileAspectRatio(width, height)

    /** what the tile shows when there is no picture */
    val title: String get() = fileName.ifBlank { "unnamed file" }
}

/**
 * The preview of a vault item.
 *
 * The extension encrypts a small JPEG of every vaulted item and stores it in
 * `media_item_previews` — without it the vault grid would be a wall of empty
 * squares.
 */
sealed interface VaultPreview {
    /** the decrypted picture bytes */
    class Image(val bytes: ByteArray) : VaultPreview

    /** this item has no preview at all */
    data object Missing : VaultPreview

    /** the preview exists but could not be read with the current key */
    data class Failed(val message: String) : VaultPreview
}

/**
 * The vault rows, plus how many of them could not be read.
 *
 * The count is reported instead of thrown: a single item encrypted with a
 * different key is a fact about that item, not a reason to hide the other
 * hundred and ninety.
 */
data class VaultLoadResult(
    val items: List<VaultItem>,
    val failed: Int,
    val total: Int,
)

/**
 * The vault: encrypted blobs on TeraBox + Telegram, unlocked with the user's
 * passcode.
 *
 * The rows keep their plaintext columns BLANK and carry `encryptedMetadata`
 * instead — the metadata is single-shot AES-GCM with the master key, and the
 * blob itself is the IVG1 chunked format from `packages/shared/vaultCrypto.js`
 * (the Kotlin port in `core/crypto/VaultCrypto.kt`).
 */
class VaultRepository(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The master key, ONLY in memory.
     *
     * It used to live in the Keystore-backed store, so it survived a restart
     * and the vault opened itself on launch — the LockedPane flashed once and
     * the vault was open again. A vault that opens itself is not locked. The
     * key is derived from the passcode on unlock and dropped on lock (and on
     * process death, which is the same as locking).
     */
    private var inMemoryKey: SecretKey? = null

    private fun client(): NeonClient {
        val connectionString = settings.neonUrl
            ?: throw ImgVaultException(
                "No Neon database is configured yet. Add your Neon connection string in Settings.",
            )
        return NeonClient(connectionString, http)
    }

    /** the master key, while the vault is unlocked (in memory only) */
    fun masterKey(): SecretKey? = inMemoryKey

    /** unlock the vault: the passcode unwraps the master key */
    suspend fun unlock(passcode: String): SecretKey {
        // the DB config is the truth (parity #24): a stale local copy
        // must never shadow it, so the local preference is dropped
        settings.vaultConfigJson = null
        val config = fetchVaultConfig()
        val key = try {
            VaultCrypto.unwrapMasterKey(config, passcode)
        } catch (error: Exception) {
            if (config.wrappedMasterKey.isEmpty() || config.kdfSalt.isEmpty()) throw error
            throw ImgVaultException("Wrong vault password.", error)
        }
        inMemoryKey = key
        // the key belongs to THIS configuration - remember which one, so a
        // changed configuration can never be read with a foreign key
        settings.vaultKeyBinding = VaultKeyBinding.idOf(config)
        return key
    }

    /** does a vault configuration row exist at all (parity #24) */
    suspend fun vaultConfigExists(): Boolean = withContext(Dispatchers.IO) {
        client().query(VAULT_CONFIG_SQL).isNotEmpty()
    }

    /**
     * Create the vault (parity #24) — extension/web semantics: mint
     * the config with [VaultCrypto.createVaultConfig], write the
     * sentinel row, read it BACK and unwrap it with the passcode
     * before calling it created. Refuses when a config already
     * exists: overwriting would orphan every encrypted item.
     */
    suspend fun createVault(passcode: String): SecretKey = withContext(Dispatchers.IO) {
        if (vaultConfigExists()) {
            throw ImgVaultException(
                "A vault already exists on this account — unlock it instead. " +
                    "Creating over it would orphan every encrypted item.",
            )
        }
        val config = VaultCrypto.createVaultConfig(passcode)
        val now = java.time.Instant.now().toString()
        saveVaultConfig(config, mapOf("mode" to "hidden", "createdAt" to now, "updatedAt" to now))
        val stored = fetchVaultConfig()
        val key = VaultCrypto.unwrapMasterKey(stored, passcode)
        val expected = VaultCrypto.unwrapMasterKey(config, passcode)
        if (!key.encoded.contentEquals(expected.encoded)) {
            throw ImgVaultException(
                "The vault was written but read back with a different key — " +
                    "do not store anything in it; create it from the extension instead.",
            )
        }
        settings.vaultConfigJson = null
        inMemoryKey = key
        settings.vaultKeyBinding = VaultKeyBinding.idOf(stored)
        key
    }

    /**
     * Change the passcode (parity #24) — extension semantics: the
     * master key is RE-WRAPPED under the new passcode, items/blobs
     * are never re-encrypted. Wrong current password fails before
     * anything is written; the new config is read back and verified
     * to unwrap to the SAME master key, and a failed verify rolls
     * the old config back.
     */
    suspend fun changePasscode(current: String, newPasscode: String) =
        withContext(Dispatchers.IO) {
            val raw = fetchVaultConfigRaw()
                ?: throw ImgVaultException("This account has no vault configuration yet.")
            val config = parseConfigObject(raw)
            val currentOk = config.passHash.isNotEmpty() &&
                VaultCrypto.hashVaultPasscode(current, config.salt) == config.passHash
            com.imgvault.app.data.vault.validateVaultPasscodeChange(
                currentOk, newPasscode, newPasscode,
            )?.let { throw ImgVaultException(it) }
            val oldKey = VaultCrypto.unwrapMasterKey(config, current)
            val rewrapped = VaultCrypto.rewrapMasterKey(config, current, newPasscode)
            val now = java.time.Instant.now().toString()
            // preserve unknown fields (mode/createdAt/…) like the JS spread
            val preserved = raw.entries
                .filter { it.key !in CONFIG_FIELDS }
                .associate { it.key to (it.value as? JsonPrimitive)?.content.orEmpty() }
                .filterValues { it.isNotEmpty() } +
                mapOf("updatedAt" to now, "passcodeUpdatedAt" to now)
            saveVaultConfig(rewrapped, preserved)
            try {
                val stored = fetchVaultConfig()
                val newKey = VaultCrypto.unwrapMasterKey(stored, newPasscode)
                if (!newKey.encoded.contentEquals(oldKey.encoded)) {
                    throw ImgVaultException("read-back key mismatch")
                }
                settings.vaultConfigJson = null
                inMemoryKey = newKey
                settings.vaultKeyBinding = VaultKeyBinding.idOf(stored)
            } catch (error: Exception) {
                // roll the old config back — a half-changed vault is
                // worse than a failed change
                runCatching { saveVaultConfig(config, preserved) }
                throw ImgVaultException(
                    "The passcode change could not be verified (${error.message}) — " +
                        "the old password was restored.",
                    error,
                )
            }
        }

    /** write the sentinel config row, extension shape */
    private suspend fun saveVaultConfig(config: VaultConfig, extraFields: Map<String, String>) {
        val configJson = kotlinx.serialization.json.buildJsonObject {
            put("salt", JsonPrimitive(config.salt))
            put("passHash", JsonPrimitive(config.passHash))
            put("kdfSalt", JsonPrimitive(config.kdfSalt))
            put("kdfIterations", JsonPrimitive(config.kdfIterations))
            put("wrappedMasterKey", JsonPrimitive(config.wrappedMasterKey))
            put("vaultVersion", JsonPrimitive(config.vaultVersion))
            extraFields.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        }
        val extraJson = kotlinx.serialization.json.buildJsonObject {
            put("systemType", JsonPrimitive("secretVaultConfig"))
            put("secretVaultConfig", configJson)
        }.toString()
        val now = java.time.Instant.now().toString()
        client().query(
            """
            insert into public.media_items
              (id, kind, is_video, is_link, page_title, description, tags,
               internal_added_timestamp, extra_metadata)
            values ('__imgvault_vault_config__', 'image', false, false,
                    'ImgVault Secret Vault Config',
                    'Internal ImgVault vault configuration', '[]'::jsonb,
                    ${'$'}1, ${'$'}2::jsonb)
            on conflict (id) do update
              set extra_metadata = excluded.extra_metadata,
                  page_title = excluded.page_title,
                  description = excluded.description,
                  updated_at = now()
            """.trimIndent(),
            listOf(JsonPrimitive(now), JsonPrimitive(extraJson)),
        )
    }

    private suspend fun fetchVaultConfigRaw(): JsonObject? {
        val row = client().query(VAULT_CONFIG_SQL).firstOrNull() ?: return null
        val config = row["extra_metadata"].asJsonObjectOrEmpty()["secretVaultConfig"]
            .asJsonObjectOrEmpty()
        return config.ifEmpty { null }
    }

    private fun parseConfigObject(config: JsonObject): VaultConfig = VaultConfig(
        salt = config["salt"].asTextOrEmpty(),
        passHash = config["passHash"].asTextOrEmpty(),
        kdfSalt = config["kdfSalt"].asTextOrEmpty(),
        kdfIterations = config["kdfIterations"].asTextOrEmpty().toIntOrNull()
            ?: VaultCrypto.KDF_ITERATIONS,
        wrappedMasterKey = config["wrappedMasterKey"].asTextOrEmpty(),
        vaultVersion = config["vaultVersion"].asTextOrEmpty().toIntOrNull()
            ?: VaultCrypto.VAULT_VERSION,
    )

    /**
     * The vault configuration, straight from the database.
     *
     * The extension stores it in the `__imgvault_vault_config__` row
     * (`extra_metadata->'secretVaultConfig'`) — the same place the web vault
     * reads it from, so the phone does not need the config pasted in by hand.
     */
    private suspend fun fetchVaultConfig(): VaultConfig = withContext(Dispatchers.IO) {
        val config = fetchVaultConfigRaw()
            ?: throw ImgVaultException(
                "This account has no vault configuration yet. Create the vault below, then it unlocks here, in the extension and on the web.",
            )
        parseConfigObject(config)
    }

    /**
     * How many vault rows exist — the locked screen's real count
     * (1.0.67 mockup: "192 items · encrypted on this device"). The
     * count needs no key: it counts rows, it decrypts nothing. Same
     * row rule as [VAULT_SQL].
     */
    suspend fun countVaultItems(): Int = withContext(Dispatchers.IO) {
        val row = client().query(COUNT_SQL).firstOrNull()
        row?.get("count").asTextOrEmpty().toIntOrNull() ?: 0
    }

    fun lock() {
        inMemoryKey = null
        // drop any key a 1.0.8/1.0.9 build stored, so the old persisted key
        // can never unlock the vault on its own again
        settings.vaultMasterKeyB64 = null
        settings.vaultKeyBinding = null
    }

    /**
     * The vault rows, with their metadata decrypted.
     *
     * The master key on the phone has to belong to the account's CURRENT vault
     * configuration — otherwise every item fails with `BAD_DECRYPT` and the
     * message says nothing about what is really wrong. A key from another
     * configuration is dropped here and the vault asks for the passcode again.
     *
     * An item whose metadata cannot be read keeps its place in the list and
     * says so; it does not take the whole vault down.
     */
    suspend fun loadVaultItems(): VaultLoadResult = withContext(Dispatchers.IO) {
        val config = fetchVaultConfig()
        if (VaultKeyBinding.isStale(settings.vaultKeyBinding, config)) {
            // the stored key does not belong to this configuration - drop it so
            // the next unlock stores the right one
            inMemoryKey = null
            settings.vaultMasterKeyB64 = null
            settings.vaultKeyBinding = null
            throw ImgVaultException(
                "The vault key stored on this phone does not belong to this account's vault " +
                    "configuration (the configuration changed - a different database, account or " +
                    "passcode). Unlock the vault again to read it.",
            )
        }

        val rows = client().query(VAULT_SQL)
        val key = masterKey()
        var failed = 0
        val items = rows.map { row ->
            val item = row.toMediaItem()
            var meta: JsonObject? = null
            var decryptError: String? = null
            if (item.encryptedMetadata.isNotEmpty()) {
                if (key == null) {
                    decryptError = "The vault is locked — unlock it to read this item."
                } else {
                    try {
                        meta = decryptMetadata(key, item.encryptedMetadata)
                    } catch (error: Exception) {
                        decryptError = error.message
                            ?: "The metadata could not be decrypted with this vault key."
                    }
                }
                if (decryptError != null) failed += 1
            }
            val fileName = meta?.get("fileName").asTextOrEmpty()
                .ifEmpty { meta?.get("originalFileName").asTextOrEmpty() }
                .ifEmpty { item.encryptedFileName }
                .ifEmpty { item.fileName }
            // the day the item belongs under: the picture's own date, and the
            // day it was vaulted when the metadata could not be read
            val dayKey = isoDayOf(meta?.get("creationDate").asTextOrEmpty())
                ?: isoDayOf(item.extra["vaultedAt"].asTextOrEmpty())
                ?: isoDayOf(item.internalAddedTimestamp)
            VaultItem(
                id = item.id,
                fileName = fileName,
                mimeType = meta?.get("mimeType").asTextOrEmpty()
                    .ifEmpty { item.encryptedMimeType },
                sizeBytes = item.fileSize ?: 0L,
                hosts = item.vaultHosts,
                raw = item,
                decryptError = decryptError,
                width = meta?.get("width").asLongOrNull()?.toInt(),
                height = meta?.get("height").asLongOrNull()?.toInt(),
                isVideo = meta?.get("isVideo").asBooleanOrFalse() || item.isVideo,
                durationLabel = durationLabelOf(
                    meta?.get("duration").asTextOrEmpty().ifEmpty { item.duration },
                ),
                dayKey = dayKey,
                tags = meta?.get("tags").asJsonListOrEmpty(),
                kind = meta?.get("kind").asTextOrEmpty().ifEmpty {
                    when {
                        meta?.get("isLink").asBooleanOrFalse() || item.isLink -> "link"
                        meta?.get("isAudio").asBooleanOrFalse() -> "audio"
                        meta?.get("isVideo").asBooleanOrFalse() || item.isVideo -> "video"
                        item.kind.isNotEmpty() -> item.kind
                        else -> "image"
                    }
                },
                description = meta?.get("description").asTextOrEmpty(),
                linkUrl = meta?.get("linkUrl").asTextOrEmpty(),
                pageTitle = meta?.get("pageTitle").asTextOrEmpty(),
                addedTimestamp = item.internalAddedTimestamp
                    .ifEmpty { item.extra["vaultedAt"].asTextOrEmpty() },
                collectionId = item.collectionId,
            )
        }
        VaultLoadResult(items = items, failed = failed, total = items.size)
    }

    /**
     * The previews of a batch of vault items, decrypted with the master key.
     *
     * One query for the whole batch — the grid asks for what is on screen, so
     * a scroll reads a page of pictures instead of one request per tile.
     */
    suspend fun loadPreviews(itemIds: List<String>): Map<String, VaultPreview> =
        withContext(Dispatchers.IO) {
            if (itemIds.isEmpty()) return@withContext emptyMap()
            val key = masterKey()
                ?: throw ImgVaultException("The vault is locked — unlock it to read this file.")
            val rows = client().query(PREVIEW_SQL, listOf(JsonArray(itemIds.map { JsonPrimitive(it) })))
            val encrypted = mutableMapOf<String, String>()
            rows.forEach { row ->
                val id = row["item_id"].asTextOrEmpty()
                val value = row["preview_encrypted"].asTextOrEmpty()
                if (id.isNotEmpty() && value.isNotEmpty()) encrypted[id] = value
            }
            itemIds.associateWith { id ->
                val value = encrypted[id]
                when {
                    value == null -> VaultPreview.Missing
                    else -> try {
                        VaultPreview.Image(VaultCrypto.decryptPreviewBytes(key, value))
                    } catch (error: Exception) {
                        VaultPreview.Failed(
                            error.message ?: "The preview could not be decrypted with this vault key.",
                        )
                    }
                }
            }
        }

    /**
     * Download + decrypt the encrypted blob of a vault item.
     *
     * The blob lives on every host the item lists, and the host order is the
     * user's default video source first (see [vaultBlobHosts]) — Telegram is
     * NOT a hardcoded constant, it is first only when the user picked it (or
     * when no other host is available). A host that fails does not hide the
     * others: every host is tried in order, and when they all fail the error
     * names them all.
     *
     * Anything else fails LOUDLY — there is no silent "preview unavailable"
     * that would look like a broken vault.
     */
    suspend fun loadVaultBytes(item: MediaItem): ByteArray = withContext(Dispatchers.IO) {
        val key = masterKey()
            ?: throw ImgVaultException("The vault is locked — unlock it to read this file.")
        val (urls, failures) = resolveVaultBlobUrls(item)
        if (urls.isEmpty()) {
            throw ImgVaultException(
                "The vault blob could not be read — " +
                    failures.ifEmpty {
                        listOf("no readable host copy is stored (open it from the extension)")
                    }.joinToString("; "),
            )
        }
        var blob: ByteArray? = null
        val errors = failures.toMutableList()
        for ((host, url) in urls) {
            try {
                blob = downloadFromUrl(url)
                break
            } catch (error: Exception) {
                errors += "$host: ${error.message ?: error::class.java.simpleName}"
            }
        }
        val bytes = blob ?: throw ImgVaultException(
            "The vault blob could not be read from any host — " + errors.joinToString("; "),
        )
        try {
            VaultCrypto.decryptBlob(key, bytes)
        } catch (error: Exception) {
            throw ImgVaultException(
                "The vault blob could not be decrypted: ${error.message ?: "wrong key or damaged file"}",
                error,
            )
        }
    }

    /**
     * Every readable copy of a vault blob as (host, direct URL),
     * resolved PER COPY from `encryptedBlobHosts` (parity #25/#27).
     * The old path treated any top-level file id as Telegram and
     * GETted the TeraBox watch page as bytes — Android-written
     * TeraBox-primary rows could never read back. Now: TeraBox copy
     * fileId = fs_id → fresh dlink minted; Telegram copy fileId →
     * Bot API getFile; uDrop copy fileId → signed download URL.
     * Legacy rows without the copies list fall back to the top-level
     * fields with the stored vaultHost naming the host. Failures are
     * collected and named, never swallowed.
     */
    suspend fun resolveVaultBlobUrls(
        item: MediaItem,
    ): Pair<List<Pair<String, String>>, List<String>> = withContext(Dispatchers.IO) {
        val copies = com.imgvault.app.data.upload.parseVaultBlobCopies(item.extra)
            .ifEmpty {
                val host = item.vaultHosts.firstOrNull().orEmpty()
                if (item.encryptedBlobFileId.isEmpty() && item.encryptedBlobUrl.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        com.imgvault.app.data.upload.VaultBlobCopy(
                            host = host.ifEmpty {
                                if (item.encryptedBlobUrl.startsWith("http")) "terabox" else "telegram"
                            },
                            encryptedBlobUrl = item.encryptedBlobUrl,
                            encryptedBlobWatchUrl = "",
                            encryptedBlobFileId = item.encryptedBlobFileId,
                            encryptedBlobMessageId = item.encryptedBlobMessageId,
                        ),
                    )
                }
            }
        val preferred = settings.current().defaultVideoSource.trim().lowercase()
        val ordered = copies.sortedBy { if (it.host == preferred) 0 else 1 }
        val urls = mutableListOf<Pair<String, String>>()
        val failures = mutableListOf<String>()
        for (copy in ordered) {
            try {
                val url = when (copy.host) {
                    "telegram" -> {
                        if (settings.telegramBotToken.isNullOrBlank()) {
                            throw ImgVaultException(
                                "no bot token is configured (add it in Settings)",
                            )
                        }
                        if (copy.encryptedBlobFileId.isEmpty()) {
                            throw ImgVaultException("no Telegram file id stored")
                        }
                        telegramFileUrl(copy.encryptedBlobFileId)
                    }
                    "terabox" -> {
                        val fsId = copy.encryptedBlobFileId
                            .ifEmpty { TeraBoxClient.fsIdFromUrl(copy.encryptedBlobUrl) }
                        val fresh = if (fsId.isNotEmpty()) {
                            ServiceLocator.teraBoxClient.resolveDlink(fsId, "")
                        } else {
                            null
                        }
                        fresh ?: copy.encryptedBlobUrl.takeIf {
                            it.startsWith("http") && !it.contains("terabox.com/main")
                        } ?: throw ImgVaultException(
                            "could not mint a fresh TeraBox download link " +
                                "(log in to TeraBox in Settings)",
                        )
                    }
                    "udrop" -> com.imgvault.app.data.upload.UDropUploader(
                        http,
                        settings.udropKey1.orEmpty(),
                        settings.udropKey2.orEmpty(),
                    ).downloadUrlFor(copy.encryptedBlobFileId)
                    else -> copy.encryptedBlobUrl.takeIf { it.startsWith("http") }
                        ?: throw ImgVaultException("unknown vault host with no direct URL")
                }
                urls += copy.host to url
            } catch (error: Exception) {
                failures += "${copy.host}: ${error.message ?: error::class.java.simpleName}"
            }
        }
        urls to failures
    }

    /**
     * Download a vault item's decrypted original (parity #28):
     * resolve copies, stream-decrypt the first that reads into
     * the stream [openStream] provides (the MediaStore pending
     * row), name every failure. A copy that fails mid-stream
     * aborts the whole download loudly — the pending row is
     * deleted by the caller, nothing half-saved remains, and a
     * retry tries the copies again. Returns bytes written.
     */
    suspend fun downloadVaultPlaintext(
        item: MediaItem,
        openStream: () -> java.io.OutputStream,
    ): Long = withContext(Dispatchers.IO) {
        val key = masterKey()
            ?: throw ImgVaultException("The vault is locked — unlock it to read this file.")
        val (urls, failures) = resolveVaultBlobUrls(item)
        val errors = failures.toMutableList()
        for ((host, url) in urls) {
            try {
                val reader = com.imgvault.app.data.vault.VaultPlaintextReader(http, url, key)
                val total = reader.totalBytes
                val out = openStream()
                reader.copyAllTo(out)
                out.flush()
                return@withContext total
            } catch (error: Exception) {
                errors += "$host: ${error.message ?: error::class.java.simpleName}"
                // if bytes already reached the caller's stream the
                // caller deletes the pending row; trying the next
                // copy into the same stream would corrupt it, so a
                // failure after opening is terminal and loud.
                throw ImgVaultException(
                    "Download from $host failed: " +
                        (error.message ?: error::class.java.simpleName) +
                        " — nothing was saved. Retry to try again.",
                    error,
                )
            }
        }
        throw ImgVaultException(
            "The vault file could not be read — " +
                errors.ifEmpty { listOf("no readable host copy is stored") }
                    .joinToString("; "),
        )
    }

    /**
     * The streamable vault video: its blob URL and the key that decrypts it.
     *
     * The player streams the blob through [VaultBlobDataSource] — nothing is
     * downloaded to a file first. A 700 MB video starts playing in seconds
     * instead of after a 700 MB download, and the phone never holds the
     * decrypted video on disk.
     */
    data class VaultVideoSource(val blobUrl: String, val key: SecretKey)

    /**
     * Pick the blob URL a vault video streams from.
     *
     * The host order is the user's default video source first (see
     * [vaultVideoHosts]) — Telegram is NOT a hardcoded constant, it is first
     * only when the user picked it (or when no other host is available). The
     * URL resolution itself can fail (the Bot API refusing the file id), so a
     * host that cannot even hand over a URL falls through to the next one.
     * The actual bytes are fetched by the player, lazily, through
     * [VaultBlobDataSource]; if the stream itself fails the player says why.
     */
    suspend fun resolveVaultVideoSource(item: VaultItem): VaultVideoSource =
        withContext(Dispatchers.IO) {
            val key = masterKey()
                ?: throw ImgVaultException("The vault is locked — unlock it to read this file.")
            // per-copy resolution (parity #27): TeraBox fs_id mints a
            // fresh dlink, Telegram file id goes through getFile,
            // uDrop regenerates its signed URL — the watch page is
            // never handed to the player as bytes.
            val (urls, failures) = resolveVaultBlobUrls(item.raw)
            val first = urls.firstOrNull()
                ?: throw ImgVaultException(
                    "The vault video could not be read — " +
                        failures.ifEmpty {
                            listOf("no readable host copy is stored")
                        }.joinToString("; "),
                )
            VaultVideoSource(first.second, key)
        }


    /**
     * The download URL of a Telegram-hosted vault blob.
     *
     * The Bot API hands over a file path, and the file itself is served from
     * `api.telegram.org/file` — the same URL the byte download uses, so the
     * video can stream it instead of holding the whole blob in memory.
     */
    private fun telegramFileUrl(fileId: String): String {
        val token = settings.telegramBotToken
            ?: throw ImgVaultException(
                "This vault blob lives on Telegram, but no bot token is configured. Add it in Settings.",
            )
        val infoUrl = "https://api.telegram.org/bot$token/getFile?file_id=$fileId"
        val infoBody = getText(infoUrl)
        val root = runCatching { json.parseToJsonElement(infoBody).jsonObject }.getOrElse { error ->
            throw ImgVaultException("Telegram getFile answered with something that is not JSON", error)
        }
        val ok = root["ok"].asTextOrEmpty() == "true"
        if (!ok) {
            val description = root["description"].asTextOrEmpty().ifEmpty { "unknown error" }
            throw ImgVaultException("Telegram refused to hand over the vault file: $description")
        }
        val filePath = root["result"].asJsonObjectOrEmpty()["file_path"].asTextOrEmpty()
            .ifEmpty { throw ImgVaultException("Telegram did not return a file path for the vault blob") }
        return "https://api.telegram.org/file/bot$token/$filePath"
    }

    private fun downloadFromUrl(url: String): ByteArray = getBytes(url)

    private fun getText(url: String): String {
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ImgVaultException("GET $url failed (HTTP ${response.code}): ${body.take(200)}")
            }
            return body
        }
    }

    private fun getBytes(url: String): ByteArray {
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ImgVaultException("GET $url failed (HTTP ${response.code})")
            }
            val body = response.body ?: throw ImgVaultException("GET $url returned no body")
            return body.bytes()
        }
    }

    private fun decryptMetadata(key: SecretKey, encrypted: String): JsonObject? {
        if (encrypted.isEmpty()) return null
        return try {
            val plain = VaultCrypto.decryptMetadata(key, encrypted)
            json.parseToJsonElement(plain).jsonObject
        } catch (error: Exception) {
            throw ImgVaultException(
                "The vault metadata could not be decrypted: ${error.message ?: "wrong key"}",
                error,
            )
        }
    }

    companion object {
        /** the 6 config fields create/change write; anything else is preserved */
        val CONFIG_FIELDS = setOf(
            "salt", "passHash", "kdfSalt", "kdfIterations", "wrappedMasterKey", "vaultVersion",
        )

        /**
         * The vault rows: an item is vaulted when it carries the vault flag or
         * any encrypted metadata (a vault MOVE blanks the plaintext columns).
         * The system rows are not vault items.
         */
        val VAULT_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where deleted_at is null
              and left(id, 9) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
              and (
                extra_metadata->>'isVaulted' = 'true'
                or extra_metadata->>'encryptedMetadata' is not null
                or extra_metadata->>'vaultHost' is not null
                or extra_metadata->>'vaultHosts' is not null
              )
            order by internal_added_timestamp desc, created_at desc
        """.trimIndent()

        /** the locked screen's count — same row rule as [VAULT_SQL], no decryption */
        val COUNT_SQL = """
            select count(*) as count
            from public.media_items
            where deleted_at is null
              and left(id, 9) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
              and (
                extra_metadata->>'isVaulted' = 'true'
                or extra_metadata->>'encryptedMetadata' is not null
                or extra_metadata->>'vaultHost' is not null
                or extra_metadata->>'vaultHosts' is not null
              )
        """.trimIndent()

        /** the vault configuration the extension writes into its own row */
        val VAULT_CONFIG_SQL = """
            select extra_metadata
            from public.media_items
            where id = '__imgvault_vault_config__'
            limit 1
        """.trimIndent()

        /**
         * The encrypted previews of a batch of vault items.
         *
         * The extension encrypts a small JPEG of every vaulted item and stores
         * it here — the only picture the phone can show without downloading
         * the encrypted blob from its host.
         */
        val PREVIEW_SQL = """
            select item_id, preview_encrypted
            from public.media_item_previews
            where item_id = any($1)
        """.trimIndent()
    }
}

/**
 * Which hosts can serve this vault blob, in the order to try them.
 *
 * The user's default video source goes first when the item has it; the rest
 * follow in the built-in order (telegram, then terabox). Telegram is NOT a
 * hardcoded constant — it is first only because the user picked it, or
 * because it is the only host left. Without a bot token Telegram is not a
 * candidate at all, so the TeraBox copy is the one that plays. A blob with
 * no host link at all has no candidates.
 */
internal fun vaultVideoHosts(
    item: VaultItem,
    defaultVideoSource: String,
    telegramTokenConfigured: Boolean,
): List<String> = vaultBlobHosts(
    item.raw.encryptedBlobFileId,
    item.raw.encryptedBlobUrl,
    defaultVideoSource,
    telegramTokenConfigured,
)

/**
 * The same host order, from the blob's own references instead of an item.
 *
 * Shared by the video path and the image path ([VaultRepository.loadVaultBytes]),
 * so the two never drift apart: the user's source first, Telegram only with
 * a token, TeraBox when there is a direct link.
 */
internal fun vaultBlobHosts(
    encryptedBlobFileId: String,
    encryptedBlobUrl: String,
    defaultVideoSource: String,
    telegramTokenConfigured: Boolean,
): List<String> {
    val available = mutableListOf<String>()
    if (encryptedBlobFileId.isNotEmpty() && telegramTokenConfigured) available += "telegram"
    if (encryptedBlobUrl.startsWith("http")) available += "terabox"
    val preferred = defaultVideoSource.trim().lowercase()
    return if (preferred in available) {
        listOf(preferred) + available.filter { it != preferred }
    } else {
        available
    }
}
