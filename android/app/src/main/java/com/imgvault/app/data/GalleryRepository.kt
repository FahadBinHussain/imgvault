package com.imgvault.app.data

import android.util.Log
import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asBooleanOrFalse
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.cache.GalleryCache
import com.imgvault.app.data.cache.GallerySyncOutcome
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.toMediaItem
import com.imgvault.app.data.trash.HostDeleter
import com.imgvault.app.data.trash.TrashLogic
import com.imgvault.app.data.upload.SavedLinkRow
import com.imgvault.app.data.upload.canonicalizeLinkUrl
import com.imgvault.app.data.upload.isSavedLink
import com.imgvault.app.data.vault.RestoredPlaintext
import com.imgvault.app.data.vault.buildMoveInLinkUpdate
import com.imgvault.app.data.vault.buildMoveInMediaUpdate
import com.imgvault.app.data.vault.buildMoveOutUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient

/** something in the data layer failed — the message names what and why */
class ImgVaultException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The gallery feed.
 *
 * The rows come straight from `public.media_items` over Neon's SQL-over-HTTP
 * API (the same query the extension runs), and the search / sort / filter
 * happen on the phone so the feed is instant.
 */
class GalleryRepository(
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

    suspend fun loadGallery(): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = client().query(GALLERY_SQL)
        rows.map { it.toMediaItem() }
    }

    /**
     * The background sync (1.0.48): fetch the feed from Neon and apply only
     * the delta to the local cache — new rows in, changed rows updated,
     * rows the fetch no longer lists (deleted / trashed / vaulted
     * elsewhere) out. The grid observes the cache, so it never waits for
     * this and never blanks while it runs. Returns what changed, for the log.
     */
    suspend fun syncGallery(cache: GalleryCache): GallerySyncOutcome {
        val fresh = loadGallery()
        val outcome = cache.applyFresh(fresh)
        Log.i(
            "ImgVault",
            "gallery sync: ${fresh.size} rows from Neon, " +
                "+${outcome.inserted} ~${outcome.updated} -${outcome.deleted} in cache",
        )
        return outcome
    }

    suspend fun loadItem(id: String): MediaItem? = withContext(Dispatchers.IO) {
        val rows = client().query(ITEM_SQL, listOf(JsonPrimitive(id)))
        rows.firstOrNull()?.toMediaItem()
    }

    /**
     * Every row the duplicate check compares against — the same query the
     * extension's `getAllImagesForDuplicateCheckNeon` runs: all rows,
     * including trash (`deleted_at` set, flagged on the item), newest
     * first. System rows are filtered out by the checker, vaulted rows
     * never count as duplicates.
     */
    suspend fun getAllForDuplicateCheck(): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = client().query(DUPLICATE_CHECK_SQL)
        rows.map { it.toMediaItem() }
    }

    /**
     * The extension's `hasSavedLinkByUrlNeon` (`storage.js:2576`): is this
     * URL already saved as a link? Active link rows only (`deleted_at is
     * null`) — a TRASHED link does NOT block a re-share — and vaulted
     * rows never count. The URL matching itself is the pure [isSavedLink].
     */
    suspend fun hasSavedLinkByUrl(url: String): Boolean = withContext(Dispatchers.IO) {
        val rows = client().query(SAVED_LINK_SQL)
        isSavedLink(
            url,
            rows.map { row ->
                SavedLinkRow(
                    linkUrl = row["link_url"].asTextOrEmpty(),
                    sourcePageUrl = row["source_page_url"].asTextOrEmpty(),
                    linkUrlCanonical = row["link_url_canonical"].asTextOrEmpty(),
                    isVaulted = row["extra_metadata"].asJsonObjectOrEmpty()["isVaulted"].asBooleanOrFalse(),
                )
            },
        )
    }

    // ------------------------------------------------------------------
    // Trash — soft delete, restore, permanent delete (extension
    // `storage.js:2611 moveToTrashNeon`, `2641 restoreFromTrashNeon`,
    // `2684 permanentlyDeleteNeon`, `2730 deleteVaultItemNeon`).
    //
    // Never ship a hard delete without the soft delete + restore around
    // it: a permanent delete that throws on a host failure keeps the row
    // (and its host ids) in trash, so the user can retry instead of
    // losing the ids — and every day trash is missing, Android-uploaded
    // Telegram posts age past the 48h Bot API delete window and become
    // permanently un-deletable.
    // ------------------------------------------------------------------

    /** the trashed rows, newest trashed first */
    suspend fun loadTrash(): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = client().query(TRASH_SQL)
        rows.map { it.toMediaItem() }
    }

    /** one trashed row, or null when it is not in trash */
    suspend fun loadTrashedItem(id: String): MediaItem? = withContext(Dispatchers.IO) {
        val rows = client().query(TRASH_ITEM_SQL, listOf(JsonPrimitive(id)))
        rows.firstOrNull()?.toMediaItem()
    }

    /** the row with no gallery / trash / vault filter — trash ops read the row as it is */
    suspend fun loadRowAny(id: String): MediaItem? = withContext(Dispatchers.IO) {
        val rows = client().query(ROW_SQL, listOf(JsonPrimitive(id)))
        rows.firstOrNull()?.toMediaItem()
    }

    /**
     * Soft delete: set `deleted_at`, drop the collection count by one.
     * Returns false when the row does not exist or is already in trash
     * (a double-tap must not decrement the count twice).
     */
    suspend fun moveToTrash(id: String, skipCollectionCount: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val current = loadRowAny(id) ?: return@withContext false
            if (current.deletedAt.isNotEmpty()) return@withContext false
            client().query(
                "update public.media_items set deleted_at = now(), updated_at = now() where id = ${'$'}1",
                listOf(JsonPrimitive(id)),
            )
            if (current.collectionId != null && !skipCollectionCount) {
                adjustCollectionCount(current.collectionId, -1)
            }
            true
        }

    /**
     * Restore a trashed row. A vault item is re-vaulted when it shows vault
     * provenance (an encrypted blob, the `wasVaulted` flag, `vaultMode:
     * hidden`, or a `vaultedAt` stamp) — otherwise a plain restore would
     * leave an encrypted .bin with no provider URLs, invisible in both
     * gallery and vault (extension 2.12.77). A plain item that only carries
     * a stale vault marker gets the marker cleared, and its encrypted
     * preview is dropped (it is meaningless outside the vault).
     */
    suspend fun restoreFromTrash(id: String): Boolean = withContext(Dispatchers.IO) {
        val current = loadTrashedItem(id) ?: return@withContext false
        val wasVault = TrashLogic.wasVaultItem(current)
        client().query(
            "update public.media_items set deleted_at = null, updated_at = now() where id = ${'$'}1",
            listOf(JsonPrimitive(id)),
        )
        val now = java.time.Instant.now().toString()
        if (wasVault) {
            mergeExtra(id, "{\"isVaulted\":true,\"wasVaulted\":false,\"vaultMode\":\"hidden\",\"vaultedAt\":\"$now\"}")
        } else if (current.wasVaulted || current.vaultMode == "hidden") {
            mergeExtra(id, "{\"wasVaulted\":false,\"vaultMode\":\"\",\"vaultedAt\":\"\"}")
        }
        if (!wasVault) {
            runCatching {
                client().query(
                    "delete from public.media_item_previews where item_id = ${'$'}1",
                    listOf(JsonPrimitive(id)),
                )
            }.onFailure {
                Log.w("ImgVault", "trash restore: vault preview cleanup failed for $id: ${it.message}")
            }
        }
        // Vaulted items are excluded from collection counts, same as the delete side.
        if (current.collectionId != null && !wasVault) {
            adjustCollectionCount(current.collectionId, 1)
        }
        true
    }

    /**
     * Delete a vault item: un-vault the visibility flag only
     * (`vaultMode` / `vaultedAt` stay as the provenance marker, plus
     * explicit `wasVaulted`, so restore-from-trash can put flag-only
     * vault items back in the vault — extension 2.12.82), then move it
     * to trash. The collection count is NOT decremented: vaulted items
     * were already excluded from their collection count when they
     * entered the vault.
     */
    suspend fun deleteVaultItem(id: String): Boolean = withContext(Dispatchers.IO) {
        loadRowAny(id) ?: return@withContext false
        mergeExtra(id, "{\"isVaulted\":false,\"wasVaulted\":true}")
        moveToTrash(id, skipCollectionCount = true)
    }

    /**
     * Apply a MEDIA move into the vault: the row keeps its id, takes the
     * opaque file name + the encrypted container type, blanks the
     * plaintext host columns, and merges the vaulted extra over the
     * stripped old extra (see `VaultMove.buildMoveInMediaUpdate`). The
     * collection count drops by one — vaulted items are excluded from
     * their collection count.
     */
    suspend fun applyVaultMoveInMedia(
        id: String,
        opaqueFileName: String,
        vaultedExtraJson: String,
    ): Unit = withContext(Dispatchers.IO) {
        val current = loadRowAny(id)
            ?: throw ImgVaultException("Item not found.")
        val (sql, params) = buildMoveInMediaUpdate(id, opaqueFileName, vaultedExtraJson)
        client().query(sql, params)
        if (current.collectionId != null) adjustCollectionCount(current.collectionId, -1)
    }

    /**
     * Apply a LINK move into the vault: no blob, no opaque name — the
     * encrypted link metadata is merged over the stripped extra and the
     * plaintext link fields are blanked (see
     * `VaultMove.buildMoveInLinkUpdate`). The collection count drops by
     * one, same as a media move-in.
     */
    suspend fun applyVaultMoveInLink(
        id: String,
        encryptedMetadata: String,
        vaultedAtIso: String,
    ): Unit = withContext(Dispatchers.IO) {
        val current = loadRowAny(id)
            ?: throw ImgVaultException("Item not found.")
        val (sql, params) = buildMoveInLinkUpdate(id, encryptedMetadata, vaultedAtIso)
        client().query(sql, params)
        if (current.collectionId != null) adjustCollectionCount(current.collectionId, -1)
    }

    /**
     * Apply a move OUT of the vault: restore the plaintext columns from
     * the decrypted metadata, clear every vault key from
     * `extra_metadata`, and merge the restored host links over it (see
     * `VaultMove.buildMoveOutUpdate`). The collection count goes back up
     * by one. The stored preview is dropped separately
     * ([deleteVaultPreview]) — the item leaves the vault for good.
     */
    suspend fun applyVaultMoveOut(
        id: String,
        restored: RestoredPlaintext,
        restoredHostExtraJson: String,
    ): Unit = withContext(Dispatchers.IO) {
        val current = loadRowAny(id)
            ?: throw ImgVaultException("Item not found.")
        val (sql, params) = buildMoveOutUpdate(id, restored, restoredHostExtraJson)
        client().query(sql, params)
        if (current.collectionId != null) adjustCollectionCount(current.collectionId, 1)
    }

    /**
     * Drop the stored encrypted preview. Called when an item leaves the
     * vault permanently (restore to gallery) — soft-delete to trash
     * KEEPS it, hard delete is covered by the FK cascade. A failed
     * delete is logged loudly and does not fail the move: the gallery
     * never reads `media_item_previews`, so a stale row is harmless.
     */
    suspend fun deleteVaultPreview(id: String): Unit = withContext(Dispatchers.IO) {
        runCatching {
            client().query(
                "delete from public.media_item_previews where item_id = ${'$'}1",
                listOf(JsonPrimitive(id)),
            )
        }.onFailure {
            Log.w("ImgVault", "vault move-out: preview cleanup failed for $id: ${it.message}")
        }
    }

    /**
     * Permanently delete a trashed row: the host copies go first
     * ([HostDeleter] — a failure throws, so the row and its host ids
     * survive in trash), then the row itself, then the stored vault
     * preview when the item was a vault item. Returns the manual
     * warnings (Filemoon / uDrop / unlocatable TeraBox) for the UI.
     */
    suspend fun permanentlyDelete(id: String, hostDeleter: HostDeleter): List<String> =
        withContext(Dispatchers.IO) {
            val current = loadTrashedItem(id)
                ?: throw ImgVaultException("Trashed item not found — it may already be deleted.")
            val warnings = hostDeleter.deleteForItem(current)
            client().query(
                "delete from public.media_items where id = ${'$'}1",
                listOf(JsonPrimitive(id)),
            )
            if (TrashLogic.wasVaultItem(current)) {
                runCatching {
                    client().query(
                        "delete from public.media_item_previews where item_id = ${'$'}1",
                        listOf(JsonPrimitive(id)),
                    )
                }.onFailure {
                    Log.w("ImgVault", "trash permanent delete: vault preview cleanup failed for $id: ${it.message}")
                }
            }
            warnings
        }

    /** permanently delete every trashed row, in order — a throw aborts the rest, like the extension */
    suspend fun emptyTrash(hostDeleter: HostDeleter): Int = withContext(Dispatchers.IO) {
        val trashed = loadTrash()
        var count = 0
        for (item in trashed) {
            permanentlyDelete(item.id, hostDeleter)
            count++
        }
        count
    }

    /** merge one JSON object into `extra_metadata` (a JSONB `||` merge) */
    private suspend fun mergeExtra(id: String, mergeJson: String) {
        client().query(
            "update public.media_items set extra_metadata = coalesce(extra_metadata, '{}'::jsonb) || ${'$'}2::jsonb, updated_at = now() where id = ${'$'}1",
            listOf(JsonPrimitive(id), JsonPrimitive(mergeJson)),
        )
    }

    /**
     * Store a freshly re-scraped link preview (self-healing refresh):
     * the `link_preview_image_url` column takes the new URL and the retry
     * gate is deleted from `extra_metadata` — removing it from only one
     * side would resurrect it from the other (the extension's
     * `withLinkPreviewUrl` lesson, via `extraMetadataDeletes`).
     */
    suspend fun saveLinkPreview(id: String, previewUrl: String): Unit = withContext(Dispatchers.IO) {
        client().query(
            "update public.media_items set link_preview_image_url = ${'$'}2, " +
                "extra_metadata = coalesce(extra_metadata, '{}'::jsonb) - '$LINK_PREVIEW_RETRY_KEY', " +
                "updated_at = now() where id = ${'$'}1",
            listOf(JsonPrimitive(id), JsonPrimitive(previewUrl)),
        )
    }

    /**
     * Gate a link item's preview refresh: the page had no usable image (or
     * still serves the dead URL), so `extra_metadata.linkPreviewRetryAt`
     * suppresses re-scraping until [retryAtMs] (now + 7 days — the
     * extension's `LINK_PREVIEW_RETRY_EXTRA_KEY`).
     */
    suspend fun setLinkPreviewRetryGate(id: String, retryAtMs: Long): Unit = withContext(Dispatchers.IO) {
        mergeExtra(id, """{"$LINK_PREVIEW_RETRY_KEY":$retryAtMs}""")
    }

    /**
     * Detail field editing (parity #32): the web PATCH shape — only the
     * named columns move, `updated_at` bumps, the image-host extra sync
     * merges over the row as read JUST before the write (never the
     * screen's stale copy). A row that is gone or in trash refuses
     * loudly; the reloaded item comes back so the screen shows what
     * Neon actually holds, not what it hoped it wrote.
     */
    suspend fun updateItemFields(id: String, edits: DetailEdits): MediaItem =
        withContext(Dispatchers.IO) {
            validateDetailEdits(edits)?.let { throw ImgVaultException(it) }
            val current = loadRowAny(id)
                ?: throw ImgVaultException("Item not found — it may already be deleted.")
            if (current.deletedAt.isNotEmpty()) {
                throw ImgVaultException("That item is in trash — restore it before editing it.")
            }
            val (sql, params) = buildDetailEditQuery(id, edits, current.extra)
            val rows = client().query(sql, params)
            if (rows.isEmpty()) {
                throw ImgVaultException(
                    "The edit did not save — the item left the gallery while editing.",
                )
            }
            loadItem(id) ?: current.withEdits(edits)
        }

    /**
     * Trash detail creation-date edit (parity #30) — the extension's
     * ONE supported trashed-row update (`updateTrashedImageNeon`
     * supports creationDate only, loudly). The row must still be in
     * trash; a restored/deleted row refuses instead of editing a
     * live item through the trash door.
     */
    suspend fun updateTrashedCreationDate(id: String, creationDate: String): MediaItem =
        withContext(Dispatchers.IO) {
            val edits = DetailEdits(creationDate = creationDate)
            validateDetailEdits(edits)?.let { throw ImgVaultException(it) }
            val current = loadTrashedItem(id)
                ?: throw ImgVaultException("That item is not in trash any more.")
            val (sql, params) = buildDetailEditQuery(
                id, edits, current.extra, trashedOnly = true,
            )
            val rows = client().query(sql, params)
            if (rows.isEmpty()) {
                throw ImgVaultException(
                    "The creation date did not save — the item left trash while editing.",
                )
            }
            loadTrashedItem(id) ?: current.withEdits(edits)
        }

    /** collection counts move only through item operations, clamped at zero (web `images/route.js`) */
    private suspend fun adjustCollectionCount(collectionId: String, delta: Int) {
        client().query(
            "update public.collections set image_count = greatest(0, image_count + ${'$'}2), updated_at = now() where id = ${'$'}1",
            listOf(JsonPrimitive(collectionId), JsonPrimitive(delta)),
        )
    }

    /**
     * Save a row for a file the app just uploaded (share-intent flow), so
     * it appears in the gallery like any other item.
     *
     * The id is stable per queue item (`android-share-<queueId>`), and the
     * insert is `ON CONFLICT (id) DO NOTHING` — a retried worker (or a
     * second run after a crash) cannot double-insert the same upload.
     * TeraBox links live in `extra_metadata` (the same shape the gallery
     * reads: teraboxUrl / teraboxWatchUrl / teraboxDirectUrl), and a
     * Telegram upload keeps its durable Bot API file_id there too.
     */
    suspend fun insertUploadedItem(
        id: String,
        title: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        isVideo: Boolean,
        teraboxPath: String = "",
        teraboxFsId: String = "",
        teraboxDirectUrl: String = "",
        teraboxWatchUrl: String = "",
        thumbUrl: String = "",
        telegramFileId: String = "",
        telegramMessageId: Long = 0L,
        /** sendVideo only: the public CDN hotlink scraped off the channel page. */
        telegramDirectUrl: String = "",
        /** the public post page (t.me/<channel>/<messageId>). */
        telegramWatchUrl: String = "",
        /** sendVideo only: the poster frame from the channel page. */
        telegramThumbUrl: String = "",
        imgbbUrl: String = "",
        imgbbDeleteUrl: String = "",
        imgbbThumbUrl: String = "",
        imgbbDisplayUrl: String = "",
        pixvidUrl: String = "",
        pixvidDeleteUrl: String = "",
        pixvidDisplayUrl: String = "",
        filemoonWatchUrl: String = "",
        filemoonDirectUrl: String = "",
        udropWatchUrl: String = "",
        udropDirectUrl: String = "",
        sha256: String = "",
        pHash: String = "",
        aHash: String = "",
        dHash: String = "",
        width: Int = 0,
        height: Int = 0,
        sourceImageUrl: String = "",
        sourcePageUrl: String = "",
        /** video length in seconds, from the file header (1.0.50) — null when unprobed */
        durationSec: Double? = null,
        /** where the file type came from — "Share intent MIME type" / "File extension" (1.0.50) */
        fileTypeSource: String = "",
        /** the file's own date (`file.lastModified()`, the share/receive time for a download) */
        creationDate: String? = null,
        /** where the creation date came from — "OS lastModified" (1.0.50) */
        creationDateSource: String = "",
        /**
         * The registry kind when it is not image/video (1.0.69):
         * "audio" (a song — `isAudio` rides in extra_metadata, the
         * extension's shape) or "scene" (a 3D bundle). Blank derives
         * image/video from [isVideo], as before.
         */
        kind: String = "",
        /** scene bundle parts (1.0.69) — the extension's scene columns */
        spzUrl: String = "",
        spzFileSize: Long? = null,
        textureUrl: String = "",
        textureFileSize: Long? = null,
        configJson: String? = null,
        /** scene host file ids for extra_metadata.sceneFiles (delete/integrity) */
        sceneHostKey: String = "",
        sceneSpzFileId: String = "",
        sceneSpzMessageId: Long = 0L,
        sceneTextureFileId: String = "",
        sceneTextureMessageId: Long = 0L,
        /** EXIF extracted at intake (parity #38) — JSON text for exif_metadata, null when none */
        exifJson: String? = null,
        /** collection + tags picked in the destination sheet (parity #8) */
        collectionId: String? = null,
        tags: List<String> = emptyList(),
    ): Unit = withContext(Dispatchers.IO) {
        val now = java.time.Instant.now().toString()
        val isAudio = kind == "audio"
        // songs ride the video hosts and keep the video link fields —
        // only the kind flags differ (extension handleVideoUpload)
        val ridesVideoHosts = isVideo || isAudio
        val extra = buildString {
            append("{")
            append("\"source\":\"android-share\"")
            if (isAudio) append(",\"isAudio\":true")
            if (teraboxPath.isNotEmpty()) append(",\"teraboxPath\":\"${teraboxPath.replace("\"", "")}\"")
            if (teraboxFsId.isNotEmpty()) append(",\"teraboxFsId\":\"$teraboxFsId\"")
            if (teraboxDirectUrl.isNotEmpty()) append(",\"teraboxDirectUrl\":\"${teraboxDirectUrl.replace("\"", "")}\"")
            if (teraboxWatchUrl.isNotEmpty()) append(",\"teraboxWatchUrl\":\"${teraboxWatchUrl.replace("\"", "")}\"")
            if (teraboxPath.isNotEmpty()) append(",\"teraboxUrl\":\"${teraboxWatchUrl.replace("\"", "")}\"")
            if (thumbUrl.isNotEmpty()) append(",\"thumbnailUrl\":\"${thumbUrl.replace("\"", "")}\"")
            if (telegramFileId.isNotEmpty()) append(",\"telegramFileId\":\"$telegramFileId\"")
            if (telegramMessageId != 0L) append(",\"telegramMessageId\":$telegramMessageId")
            // Telegram sendVideo (mp4): the hotlink nests under
            // extra_metadata.videoHosts.telegram — the extension's
            // buildVideoProviderLinkFromResult shape (watchUrl,
            // directUrl, fileId, messageId, thumbnailUrl) — because the
            // grid reads videoHosts for the player, and a top-level-only
            // URL is invisible to it. A private channel stores its post
            // page as the direct link (no public CDN url exists); the
            // player skips t.me post pages (MediaItem.displayVideo),
            // exactly like the extension's video link picker.
            if (ridesVideoHosts && (telegramDirectUrl.isNotEmpty() || telegramWatchUrl.isNotEmpty())) {
                if (telegramWatchUrl.isNotEmpty()) append(",\"telegramWatchUrl\":\"${telegramWatchUrl.replace("\"", "")}\"")
                append(",\"telegramDirectUrl\":\"${telegramDirectUrl.ifEmpty { telegramWatchUrl }.replace("\"", "")}\"")
                val hostJson = "{\"url\":\"${telegramWatchUrl.replace("\"", "")}\"," +
                    "\"watchUrl\":\"${telegramWatchUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${telegramDirectUrl.ifEmpty { telegramWatchUrl }.replace("\"", "")}\"," +
                    "\"fileId\":\"$telegramFileId\"," +
                    "\"messageId\":\"$telegramMessageId\"," +
                    "\"thumbnailUrl\":\"${telegramThumbUrl.replace("\"", "")}\"}"
                append(",\"videoHosts\":{\"telegram\":$hostJson}")
            }
            // ImgBB (1.0.46): same nesting as TeraBox — the grid only
            // reads imageHosts / videoHosts for the picture, so a
            // top-level imgbbUrl alone is invisible to it.
            if (imgbbUrl.isNotEmpty()) {
                append(",\"imgbbUrl\":\"${imgbbUrl.replace("\"", "")}\"")
                if (imgbbDeleteUrl.isNotEmpty()) append(",\"imgbbDeleteUrl\":\"${imgbbDeleteUrl.replace("\"", "")}\"")
                if (imgbbThumbUrl.isNotEmpty()) append(",\"imgbbThumbUrl\":\"${imgbbThumbUrl.replace("\"", "")}\"")
                val hostJson = "{\"url\":\"${imgbbUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${imgbbDisplayUrl.replace("\"", "")}\"," +
                    "\"deleteUrl\":\"${imgbbDeleteUrl.replace("\"", "")}\"," +
                    "\"thumbnailUrl\":\"${imgbbThumbUrl.replace("\"", "")}\"}"
                append(",\"imageHosts\":{\"imgbb\":$hostJson}")
            }
            // Pixvid: the same nesting as ImgBB — top-level aliases for
            // the MediaItem fallback read, imageHosts.pixvid for the grid.
            if (pixvidUrl.isNotEmpty()) {
                append(",\"pixvidUrl\":\"${pixvidUrl.replace("\"", "")}\"")
                if (pixvidDeleteUrl.isNotEmpty()) append(",\"pixvidDeleteUrl\":\"${pixvidDeleteUrl.replace("\"", "")}\"")
                val hostJson = "{\"url\":\"${pixvidUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${pixvidDisplayUrl.replace("\"", "")}\"," +
                    "\"deleteUrl\":\"${pixvidDeleteUrl.replace("\"", "")}\"}"
                append(",\"imageHosts\":{\"pixvid\":$hostJson}")
            }
            // Filemoon / uDrop: videos go under videoHosts, never
            // top-level-only — the grid reads videoHosts for the player,
            // and a bare filemoonWatchUrl would be invisible to it.
            // (MediaItem.fromRow has no extra fallback for these two, so
            // the nested entry is the ONLY path the grid sees.)
            if (filemoonWatchUrl.isNotEmpty()) {
                append(",\"filemoonWatchUrl\":\"${filemoonWatchUrl.replace("\"", "")}\"")
                append(",\"filemoonDirectUrl\":\"${filemoonDirectUrl.replace("\"", "")}\"")
                val hostJson = "{\"url\":\"${filemoonWatchUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${filemoonDirectUrl.replace("\"", "")}\"}"
                append(",\"videoHosts\":{\"filemoon\":$hostJson}")
            }
            if (udropWatchUrl.isNotEmpty()) {
                append(",\"udropWatchUrl\":\"${udropWatchUrl.replace("\"", "")}\"")
                append(",\"udropDirectUrl\":\"${udropDirectUrl.replace("\"", "")}\"")
                val hostJson = "{\"url\":\"${udropWatchUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${udropDirectUrl.replace("\"", "")}\"}"
                append(",\"videoHosts\":{\"udrop\":$hostJson}")
            }
            // The grid only reads imageHosts / videoHosts for the picture
            // (MediaItem.displayImage / thumbnail). A top-level
            // teraboxDirectUrl is invisible to it — a video finds it via
            // videoHosts' top-level fallback, an image shows the broken
            // placeholder. So nest the host link where the grid looks.
            if (teraboxDirectUrl.isNotEmpty()) {
                val hostJson = "{\"url\":\"${teraboxWatchUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${teraboxDirectUrl.replace("\"", "")}\"," +
                    "\"thumbnailUrl\":\"${thumbUrl.replace("\"", "")}\"}"
                if (ridesVideoHosts) append(",\"videoHosts\":{\"terabox\":$hostJson}")
                else append(",\"imageHosts\":{\"terabox\":$hostJson}")
            }
            // Scene (1.0.69): the columns carry spz/texture/config;
            // extra_metadata.sceneFiles carries the host file ids the
            // extension's integrity/delete paths read (telegram has
            // no watch/direct columns, so its ids MUST live here).
            if (kind == "scene" && sceneHostKey.isNotEmpty()) {
                fun scenePart(fileId: String, messageId: Long, name: String): String =
                    "{\"fileId\":\"$fileId\",\"filename\":\"${name.replace("\"", "")}\"" +
                        if (messageId != 0L) ",\"messageId\":\"$messageId\"}" else "}"
                val texturePart = if (textureUrl.isNotEmpty()) {
                    ",\"texture\":${scenePart(sceneTextureFileId, sceneTextureMessageId, "texture.webp")}"
                } else {
                    ""
                }
                append(
                    ",\"sceneFiles\":{\"host\":\"$sceneHostKey\",\"$sceneHostKey\":" +
                        "{\"spz\":${scenePart(sceneSpzFileId, sceneSpzMessageId, fileName)}$texturePart}}",
                )
                if (sceneSpzFileId.isNotEmpty()) {
                    append(",\"sceneSpzFileId\":\"$sceneSpzFileId\"")
                }
                if (sceneTextureFileId.isNotEmpty()) {
                    append(",\"sceneTextureFileId\":\"$sceneTextureFileId\"")
                }
            }
            append("}")
        }
        val (sql, params) = buildInsertUploadedItemQuery(
            id = id,
            title = title,
            fileName = fileName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            isVideo = isVideo,
            teraboxPath = teraboxPath,
            teraboxFsId = teraboxFsId,
            teraboxDirectUrl = teraboxDirectUrl,
            teraboxWatchUrl = teraboxWatchUrl,
            thumbUrl = thumbUrl,
            telegramFileId = telegramFileId,
            telegramMessageId = telegramMessageId,
            imgbbUrl = imgbbUrl,
            imgbbDeleteUrl = imgbbDeleteUrl,
            imgbbThumbUrl = imgbbThumbUrl,
            imgbbDisplayUrl = imgbbDisplayUrl,
            sha256 = sha256,
            pHash = pHash,
            aHash = aHash,
            dHash = dHash,
            width = width,
            height = height,
            sourceImageUrl = sourceImageUrl,
            sourcePageUrl = sourcePageUrl,
            durationSec = durationSec,
            fileTypeSource = fileTypeSource,
            creationDate = creationDate,
            creationDateSource = creationDateSource,
            extra = extra,
            now = now,
            kind = kind,
            spzUrl = spzUrl,
            spzFileSize = spzFileSize,
            textureUrl = textureUrl,
            textureFileSize = textureFileSize,
            configJson = configJson,
            exifJson = exifJson,
            collectionId = collectionId,
            tags = tags,
        )
        val inserted = client().query(sql, params)
        // the collection count moves only when the row actually
        // landed (parity #8): a retried worker hits ON CONFLICT DO
        // NOTHING, returns no id, and must not count twice
        if (inserted.isNotEmpty() && !collectionId.isNullOrBlank()) {
            adjustCollectionCount(collectionId, 1)
        }
    }

    /**
     * Save a link item (parity #4) — the extension's context-menu
     * `saveLinkToImgVault` row: kind `link`, is_link true, the URL
     * verbatim + its canonical form, the scraped og preview ('' when
     * the page had none — the tile heal retries later), the origin
     * favicon, everything else empty/null, extra_metadata `{}`.
     * Same stable-id + ON CONFLICT DO NOTHING as the upload insert,
     * so a double-tap or a crash-retry cannot double-save.
     */
    suspend fun insertLinkItem(
        id: String,
        linkUrl: String,
        pageTitle: String,
        previewImageUrl: String,
        faviconUrl: String,
        /** collection + tags picked in the destination sheet (parity #8) */
        collectionId: String? = null,
        tags: List<String> = emptyList(),
    ): Unit = withContext(Dispatchers.IO) {
        val now = java.time.Instant.now().toString()
        val (sql, params) = buildInsertLinkItemQuery(
            id = id,
            linkUrl = linkUrl,
            pageTitle = pageTitle,
            previewImageUrl = previewImageUrl,
            faviconUrl = faviconUrl,
            now = now,
            collectionId = collectionId,
            tags = tags,
        )
        val inserted = client().query(sql, params)
        // count moves only when the row landed — a double-tap hits
        // ON CONFLICT DO NOTHING and must not count twice (#8)
        if (inserted.isNotEmpty() && !collectionId.isNullOrBlank()) {
            adjustCollectionCount(collectionId, 1)
        }
    }

    /**
     * A vaulted upload — the extension's `saveVaultedUpload` shape: the
     * plaintext columns stay BLANK (page_title '', file_name is the
     * opaque `.bin`, file_type is the encrypted container), the real
     * name / kind / size live inside the ENCRYPTED metadata in
     * `extra_metadata`, and `file_size` is the PLAINTEXT size. The
     * insert is `ON CONFLICT (id) DO NOTHING`, same as the gallery
     * insert — a retried worker cannot double-insert the same vault
     * item.
     */
    suspend fun insertVaultedItem(
        id: String,
        kind: String,
        isVideo: Boolean,
        opaqueFileName: String,
        plainSizeBytes: Long,
        creationDate: String?,
        durationSec: Double?,
        extraJson: String,
        sourcePageUrl: String,
        /**
         * Collection picked in the sheet (parity #8). Stored on the
         * row like a move-in keeps it, but the count does NOT move —
         * vaulted items are excluded from their collection count;
         * move-out increments it then.
         */
        collectionId: String? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val now = java.time.Instant.now().toString()
        val sql = """
            insert into public.media_items
              (id, kind, is_video, is_link, page_title, file_name, file_size,
               file_type, file_type_source, internal_added_timestamp, creation_date,
               duration, extra_metadata, source_page_url, collection_id)
            values (${'$'}1, ${'$'}2, ${'$'}3, false, '', ${'$'}4, ${'$'}5,
                    'application/octet-stream', 'Encrypted vault item', ${'$'}6, ${'$'}7,
                    ${'$'}8, ${'$'}9::jsonb, ${'$'}10, ${'$'}11)
            on conflict (id) do nothing
        """.trimIndent()
        client().query(
            sql,
            listOf(
                JsonPrimitive(id),
                JsonPrimitive(kind),
                JsonPrimitive(isVideo),
                JsonPrimitive(opaqueFileName),
                JsonPrimitive(plainSizeBytes),
                JsonPrimitive(now),
                if (creationDate.isNullOrBlank()) JsonNull else JsonPrimitive(creationDate),
                if (durationSec != null) JsonPrimitive(durationSec) else JsonNull,
                JsonPrimitive(extraJson),
                JsonPrimitive(sourcePageUrl),
                if (collectionId.isNullOrBlank()) JsonNull else JsonPrimitive(collectionId),
            ),
        )
    }

    /**
     * The encrypted preview for a vault item — the extension's
     * `saveVaultPreviewNeon`: one row per item, upserted. Neon only
     * ever sees ciphertext; the vault page decrypts it with the master
     * key.
     */
    suspend fun saveVaultPreview(id: String, encryptedPreviewB64: String): Unit =
        withContext(Dispatchers.IO) {
            val sql = """
                insert into public.media_item_previews (item_id, preview_encrypted)
                values (${'$'}1, ${'$'}2)
                on conflict (item_id) do update
                  set preview_encrypted = excluded.preview_encrypted, created_at = now()
            """.trimIndent()
            client().query(sql, listOf(JsonPrimitive(id), JsonPrimitive(encryptedPreviewB64)))
        }

    companion object {
        /** extra_metadata key holding the link-preview retry timestamp (extension: LINK_PREVIEW_RETRY_EXTRA_KEY) */
        const val LINK_PREVIEW_RETRY_KEY = "linkPreviewRetryAt"

        /**
         * The gallery insert as pure SQL + params (1.0.50) — the Neon call
         * itself needs a database, but the SHAPE is pinned by unit tests
         * (`GalleryRepositoryTest`): the duration / file-type-source /
         * creation-date columns land, in order, with the right values.
         *
         * `creation_date` is the file's own date when the caller has one
         * (`file.lastModified()` — the share/receive time for a
         * downloaded link file), else the insert time — and the source
         * column says which one it is, never faked: a date with no named
         * source reads "OS lastModified" (the only producer), a missing
         * date reads "Current timestamp (share/receive time)".
         */
        @Suppress("LongParameterList")
        fun buildInsertUploadedItemQuery(
            id: String,
            title: String,
            fileName: String,
            mimeType: String,
            sizeBytes: Long,
            isVideo: Boolean,
            teraboxPath: String = "",
            teraboxFsId: String = "",
            teraboxDirectUrl: String = "",
            teraboxWatchUrl: String = "",
            thumbUrl: String = "",
            telegramFileId: String = "",
            telegramMessageId: Long = 0L,
            imgbbUrl: String = "",
            imgbbDeleteUrl: String = "",
            imgbbThumbUrl: String = "",
            imgbbDisplayUrl: String = "",
            sha256: String = "",
            pHash: String = "",
            aHash: String = "",
            dHash: String = "",
            width: Int = 0,
            height: Int = 0,
            sourceImageUrl: String = "",
            sourcePageUrl: String = "",
            durationSec: Double? = null,
            fileTypeSource: String = "",
            creationDate: String? = null,
            creationDateSource: String = "",
            extra: String,
            now: String,
            kind: String = "",
            spzUrl: String = "",
            spzFileSize: Long? = null,
            textureUrl: String = "",
            textureFileSize: Long? = null,
            configJson: String? = null,
            exifJson: String? = null,
            collectionId: String? = null,
            tags: List<String> = emptyList(),
        ): Pair<String, List<JsonElement>> {
            val storedKind = kind.ifBlank { if (isVideo) "video" else "image" }
            val extension = fileName.substringAfterLast('.', "").lowercase()
            // audio rows carry the mime (extension shape: fileType
            // audio/mpeg — the Audio chip and isAudio read it);
            // scene rows carry model/<ext> (the direct-3D shape).
            val fileType = when (storedKind) {
                "audio" -> mimeType.takeIf { it.startsWith("audio/") }
                    ?: extension.ifBlank { "audio" }
                "scene" -> "model/${extension.ifBlank { "spz" }}"
                else -> extension.ifBlank {
                    mimeType.substringAfter('/', "").ifBlank { storedKind }
                }
            }
            val storedCreationDate = creationDate ?: now
            val storedCreationDateSource = creationDateSource.ifEmpty {
                if (creationDate.isNullOrBlank()) "Current timestamp (share/receive time)"
                else "OS lastModified"
            }
            val sql = """
                insert into public.media_items
                  (id, kind, is_video, is_link, page_title, file_name, file_size,
                   file_type, internal_added_timestamp, creation_date, extra_metadata,
                   sha256, p_hash, a_hash, d_hash, width, height,
                   source_image_url, source_page_url,
                   duration, file_type_source, creation_date_source,
                   spz_url, spz_file_size, texture_url, texture_file_size, config_json,
                   exif_metadata, tags, collection_id)
                values (${'$'}1, ${'$'}2, ${'$'}3, false, ${'$'}4, ${'$'}5, ${'$'}6,
                        ${'$'}7, ${'$'}8, ${'$'}20, ${'$'}9::jsonb,
                        ${'$'}10, ${'$'}11, ${'$'}12, ${'$'}13, ${'$'}14, ${'$'}15,
                        ${'$'}16, ${'$'}17,
                        ${'$'}18, ${'$'}19, ${'$'}21,
                        ${'$'}22, ${'$'}23, ${'$'}24, ${'$'}25, ${'$'}26,
                        ${'$'}27::jsonb, ${'$'}28::jsonb, ${'$'}29)
                on conflict (id) do nothing
                returning id
            """.trimIndent()
            val params = listOf(
                JsonPrimitive(id),
                JsonPrimitive(storedKind),
                JsonPrimitive(isVideo),
                JsonPrimitive(title),
                JsonPrimitive(fileName),
                JsonPrimitive(sizeBytes),
                JsonPrimitive(fileType),
                JsonPrimitive(now),
                JsonPrimitive(extra),
                JsonPrimitive(sha256),
                JsonPrimitive(pHash),
                JsonPrimitive(aHash),
                JsonPrimitive(dHash),
                if (width > 0) JsonPrimitive(width) else JsonNull,
                if (height > 0) JsonPrimitive(height) else JsonNull,
                JsonPrimitive(sourceImageUrl),
                JsonPrimitive(sourcePageUrl),
                if (durationSec != null) JsonPrimitive(durationSec) else JsonNull,
                JsonPrimitive(fileTypeSource),
                JsonPrimitive(storedCreationDate),
                JsonPrimitive(storedCreationDateSource),
                JsonPrimitive(spzUrl),
                if (spzFileSize != null) JsonPrimitive(spzFileSize) else JsonNull,
                JsonPrimitive(textureUrl),
                if (textureFileSize != null) JsonPrimitive(textureFileSize) else JsonNull,
                if (configJson.isNullOrBlank()) JsonNull else JsonPrimitive(configJson),
                if (exifJson.isNullOrBlank()) JsonNull else JsonPrimitive(exifJson),
                // tags the way both platforms store them (jsonb array,
                // normalized like the detail editor) + the picked
                // collection, null when none was picked (parity #8)
                JsonPrimitive(
                    JsonArray(normalizeEditTags(tags).map { JsonPrimitive(it) }).toString(),
                ),
                if (collectionId.isNullOrBlank()) JsonNull else JsonPrimitive(collectionId),
            )
            return sql to params
        }

        /**
         * The link insert as pure SQL + params (parity #4) — the
         * extension's `saveLinkToImgVault` row shape: kind `link`,
         * is_link true, file_type '', host/hash columns empty,
         * sizes/dimensions null, extra_metadata `{}` (the preview
         * lives ONLY in link_preview_image_url). The canonical is
         * Android's `canonicalizeLinkUrl` — the same form both
         * platforms' dup checks compare against.
         */
        fun buildInsertLinkItemQuery(
            id: String,
            linkUrl: String,
            pageTitle: String,
            previewImageUrl: String,
            faviconUrl: String,
            now: String,
            collectionId: String? = null,
            tags: List<String> = emptyList(),
        ): Pair<String, List<JsonElement>> {
            val sql = """
                insert into public.media_items
                  (id, kind, is_video, is_link, page_title, description, tags,
                   file_name, file_size, file_type, file_type_source,
                   internal_added_timestamp, creation_date, extra_metadata,
                   source_image_url, source_page_url,
                   link_url, link_url_canonical, link_preview_image_url,
                   favicon_url, last_visited_at, collection_id)
                values (${'$'}1, 'link', false, true, ${'$'}2, '', ${'$'}8::jsonb,
                        '', null, '', '',
                        ${'$'}3, null, '{}'::jsonb,
                        '', '',
                        ${'$'}4, ${'$'}5, ${'$'}6,
                        ${'$'}7, ${'$'}3, ${'$'}9)
                on conflict (id) do nothing
                returning id
            """.trimIndent()
            val params = listOf(
                JsonPrimitive(id),
                JsonPrimitive(pageTitle),
                JsonPrimitive(now),
                JsonPrimitive(linkUrl),
                JsonPrimitive(canonicalizeLinkUrl(linkUrl)),
                JsonPrimitive(previewImageUrl),
                JsonPrimitive(faviconUrl),
                JsonPrimitive(
                    JsonArray(normalizeEditTags(tags).map { JsonPrimitive(it) }).toString(),
                ),
                if (collectionId.isNullOrBlank()) JsonNull else JsonPrimitive(collectionId),
            )
            return sql to params
        }

        /**
         * The gallery query — the same columns and the same order as the
         * extension's `getImagesNeon`.
         *
         * The filters are the ones the web gallery runs: a vaulted item lives
         * in the Secret Vault, not in the gallery, and the system rows (the
         * vault config item) are not media at all.
         */
        val GALLERY_SQL = """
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
              and coalesce(lower(extra_metadata->>'isVaulted'), 'false') not in ('true', '1', 'yes')
            order by internal_added_timestamp desc, created_at desc
        """.trimIndent()

        /**
         * The link-dup fetch — the same query the extension's
         * `hasSavedLinkByUrlNeon` runs: active link rows only. A trashed
         * link (`deleted_at` set) never reaches the matcher, so it does
         * NOT block a re-share.
         */
        val SAVED_LINK_SQL = """
            select link_url, source_page_url, link_url_canonical, extra_metadata
            from public.media_items
            where is_link = true and deleted_at is null
        """.trimIndent()

        /**
         * The duplicate-check fetch — the same columns the extension's
         * `getAllImagesForDuplicateCheckNeon` reads. No WHERE clause on
         * purpose: trashed rows count as duplicates too (the extension
         * checks active AND trash); the checker filters system/vaulted
         * rows out in code.
         */
        val DUPLICATE_CHECK_SQL = """
            select
              id, is_video, is_link, page_title, source_image_url, source_page_url,
              sha256, p_hash, a_hash, d_hash, width, height, file_type,
              file_name, file_size, deleted_at,
              internal_added_timestamp, extra_metadata
            from public.media_items
            order by internal_added_timestamp desc
        """.trimIndent()

        val ITEM_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash, exif_metadata,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where id = ${'$'}1 and deleted_at is null
              and left(id, 9) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
              and coalesce(lower(extra_metadata->>'isVaulted'), 'false') not in ('true', '1', 'yes')
            limit 1
        """.trimIndent()

        /**
         * The trash feed — the same columns as the gallery, but
         * `deleted_at is not null`, newest trashed first. No `isVaulted`
         * exclusion: a row trashed while vaulted (the extension un-vaults
         * before trash, but a row can still carry the flag) must still
         * show in trash so restore can re-vault it.
         */
        val TRASH_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash, exif_metadata,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where deleted_at is not null
              and left(id, 9) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
            order by deleted_at desc
        """.trimIndent()

        val TRASH_ITEM_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash, exif_metadata,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where id = ${'$'}1 and deleted_at is not null
            limit 1
        """.trimIndent()

        val ROW_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash, exif_metadata,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where id = ${'$'}1
            limit 1
        """.trimIndent()
    }
}
