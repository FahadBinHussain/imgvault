package com.imgvault.app.data

import android.util.Log
import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asBooleanOrFalse
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.bulk.BulkProgress
import com.imgvault.app.data.bulk.BulkResult
import com.imgvault.app.data.bulk.runBulk
import com.imgvault.app.data.cache.GalleryCache
import com.imgvault.app.data.cache.GallerySyncOutcome
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.model.toMediaItem
import com.imgvault.app.data.resolve.hostUnsupportedDismissedExtra
import com.imgvault.app.data.resolve.isPendingUploadItem
import com.imgvault.app.data.resolve.removeHostCopyExtra
import com.imgvault.app.data.resolve.withoutPendingUploadFlags
import com.imgvault.app.data.trash.HostDeleter
import com.imgvault.app.data.trash.TrashLogic
import com.imgvault.app.data.upload.SavedLinkRow
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadedHostCopy
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.canonicalizeLinkUrl
import com.imgvault.app.data.upload.isSavedLink
import com.imgvault.app.data.vault.RestoredPlaintext
import com.imgvault.app.data.vault.buildMoveInLinkUpdate
import com.imgvault.app.data.vault.buildMoveInMediaUpdate
import com.imgvault.app.data.vault.buildMoveOutUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

/** something in the data layer failed — the message names what and why */
class ImgVaultException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * How an uploaded item's gallery row landed (1.0.101, extended
 * 1.0.103): a fresh row, the queue row's earlier row updated in
 * place, different content landed as its own new row (the earlier
 * row untouched), or a row that failed post-insert verification
 * repaired into a fresh row. The caller names every case except a
 * plain fresh insert in the queue result — a merge, a split and a
 * repair are never silent.
 */
enum class InsertUploadedOutcome {
    INSERTED,
    UPDATED_EXISTING,
    DIFFERENT_CONTENT_NEW_ITEM,
    REPAIRED_NEW_ITEM,
}

/**
 * Where an upload landed: the outcome plus the FINAL row id, which
 * differs from the requested id exactly when the content-addressed
 * or repair path took over (1.0.103).
 */
data class InsertUploadedResult(
    val outcome: InsertUploadedOutcome,
    val id: String,
)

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
    /**
     * One gallery sync at a time (1.0.101). Resume, pull-to-refresh and
     * the upload worker can all sync at once; unserialized, a sync whose
     * fetch predates a just-inserted row applies AFTER the sync that
     * added it and its delta deletes the new row from the cache
     * (deleteIds = cached ids the stale fetch does not list) — the
     * upload succeeded, the gallery never showed it. Serialized, the
     * later sync fetches after the earlier one applied, so its fetch
     * is never the stale one.
     */
    private val syncMutex = Mutex()

    suspend fun syncGallery(cache: GalleryCache): GallerySyncOutcome =
        syncMutex.withLock {
            val fresh = loadGallery()
            val outcome = cache.applyFresh(fresh)
            Log.i(
                "ImgVault",
                "gallery sync: ${fresh.size} rows from Neon, " +
                    "+${outcome.inserted} ~${outcome.updated} -${outcome.deleted} in cache",
            )
            outcome
        }

    suspend fun loadItem(id: String): MediaItem? = withContext(Dispatchers.IO) {
        val rows = client().query(ITEM_SQL, listOf(JsonPrimitive(id)))
        rows.firstOrNull()?.toMediaItem()
    }

    /**
     * Every media row for host-integrity Resolve (parity #15):
     * gallery + vault-hidden + trash, full host columns. Judging
     * filters inside the classifier; trash/vault rows ride along so
     * their host files are never offered as orphans with delete
     * buttons (the extension never loads trash — its Resolve puts
     * delete buttons on trashed items' live files). System/config
     * rows are excluded in SQL with the correct 11-char prefix.
     */
    suspend fun loadResolveRows(): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = client().query(RESOLVE_SQL)
        rows.map { it.toMediaItem() }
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

    /**
     * Permanently delete every trashed row — partial progress
     * (1.0.86): every item is tried, one blocked item (e.g. a
     * Telegram post with no bot token) no longer stops the batch.
     * Fail-closed per item stays: a failed host cleanup keeps THAT
     * row in trash; the result counts + names every failure.
     */
    suspend fun emptyTrash(
        hostDeleter: HostDeleter,
        onProgress: (BulkProgress) -> Unit = {},
    ): BulkResult = withContext(Dispatchers.IO) {
        runBulk(
            items = loadTrash(),
            labelOf = { it.title.ifBlank { it.fileName.ifBlank { it.id } } },
            onProgress = onProgress,
        ) { item ->
            permanentlyDelete(item.id, hostDeleter)
        }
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
     * insert upserts on conflict — the extension's `upsertMediaRowNeon`
     * shape. It used to be `ON CONFLICT (id) DO NOTHING` (1.0.101 bug):
     * when an earlier attempt of the same queue row had already landed
     * the row (then the worker died before DONE, or the row was trashed
     * meanwhile), the retry uploaded to the host, reported success, and
     * the gallery row stayed stale / trashed / buried — the new image
     * never showed. Now the conflict updates the row in place, clears
     * `deleted_at`, and bumps `internal_added_timestamp` to now so the
     * item lands at the top of the gallery; the outcome names the
     * update so the queue result can say so. A vaulted row is the one
     * exception: the update refuses it (plaintext must never overwrite
     * a vault row) and the caller fails loudly naming the vault.
     * TeraBox links live in `extra_metadata` (the same shape the gallery
     * reads: teraboxUrl / teraboxWatchUrl / teraboxDirectUrl), and a
     * Telegram upload keeps its durable Bot API file_id there too.
     *
     * Content identity (1.0.103, the standing invariant in
     * [UploadLandingLogic]): success means a VISIBLE gallery row
     * carries the UPLOADED content. The row already under [id] is
     * read first (sha256 / file_size / deleted_at / vault flag):
     * same hash (or either blank) upserts as above, but a different
     * non-blank hash is different content — the old row (a trashed
     * wrong-content row stays trashed) is never touched and the
     * upload lands under a deterministic content-addressed id
     * instead. After the insert, whichever id landed, the row is
     * re-read and verified (exists, not trashed/vaulted, sha256 and
     * file_size match, a landed host copy identity stored); a
     * mismatch repairs ONCE into a fresh content-addressed row and
     * re-verifies, and a second mismatch throws naming it — the
     * queue fails, never reports a success the gallery cannot show.
     * This is the single insert every host leg lands through, so
     * the invariant holds for all hosts symmetrically.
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
        filemoonFileId: String = "",
        udropFileId: String = "",
        udropDeleteUrl: String = "",
        /**
         * Every landed host copy (parity #7). When non-empty the
         * per-host params above are derived from the copies, so a
         * multi-host upload inserts ONE row carrying every copy.
         */
        hostCopies: List<UploadedHostCopy> = emptyList(),
    ): InsertUploadedResult = withContext(Dispatchers.IO) {
        val now = java.time.Instant.now().toString()
        val isAudio = kind == "audio"
        // songs ride the video hosts and keep the video link fields —
        // only the kind flags differ (extension handleVideoUpload)
        val ridesVideoHosts = isVideo || isAudio
        val copies = hostCopies.distinctBy { it.destination }.ifEmpty {
            legacyHostCopies(
                teraboxPath, teraboxFsId, teraboxDirectUrl, teraboxWatchUrl, thumbUrl,
                telegramFileId, telegramMessageId, telegramDirectUrl, telegramWatchUrl,
                telegramThumbUrl, imgbbUrl, imgbbDeleteUrl, imgbbThumbUrl, imgbbDisplayUrl,
                pixvidUrl, pixvidDeleteUrl, pixvidDisplayUrl,
                filemoonWatchUrl, filemoonDirectUrl, filemoonFileId,
                udropWatchUrl, udropDirectUrl, udropFileId, udropDeleteUrl,
                spzUrl, textureUrl, sceneHostKey, sceneSpzFileId, sceneSpzMessageId,
                sceneTextureFileId, sceneTextureMessageId,
            )
        }
        fun copyOf(destination: UploadDestination): UploadedHostCopy? =
            copies.firstOrNull { it.destination == destination }
        val teraboxCopy = copyOf(UploadDestination.TERABOX)
        val telegramCopy = copyOf(UploadDestination.TELEGRAM)
        val imgbbCopy = copyOf(UploadDestination.IMGBB)
        val pixvidCopy = copyOf(UploadDestination.PIXVID)
        val sceneCopy = copies.firstOrNull { it.sceneSpzUrl.isNotEmpty() }
        val extra = buildUploadedExtra(
            copies = copies,
            isAudio = isAudio,
            ridesVideoHosts = ridesVideoHosts,
            kind = kind,
            fileName = fileName,
            thumbUrl = thumbUrl.ifEmpty {
                copies.firstOrNull { it.thumbUrl.isNotEmpty() }?.thumbUrl.orEmpty()
            },
        ).toString()
        // content identity first (1.0.103): read the row already
        // under the requested id before writing anything. Different
        // non-blank hash = different content — that row is never
        // touched (a trashed wrong-content row stays trashed) and
        // the upload lands content-addressed instead.
        val seed = buildString {
            append(fileName)
            append('|')
            append(sizeBytes)
            copies.forEach { copy ->
                append('|')
                append(copy.hostKey)
                hostCopyIdentities(copy).sorted().forEach { append('|'); append(it) }
            }
        }
        val candidates = insertIdCandidates(id, sha256, seed)
        val existingShaById = linkedMapOf<String, String?>()
        for (candidate in candidates) {
            val existing = loadRowAny(candidate)?.existingIdentity()
            existingShaById[candidate] = existing?.sha256
            // stop at the first id this content may land on — later
            // candidates are only read when earlier ones conflict
            if (existing == null || hashesCompatible(existing.sha256, sha256)) break
        }
        val targetId = chooseInsertId(candidates, sha256, existingShaById)
            ?: throw ImgVaultException(
                "The host copy landed, but every gallery row id for this " +
                    "item already holds different content, so the upload " +
                    "was not merged into any of them. Resolve the item " +
                    "in Resolve, then retry.",
            )
        val differentContent = targetId != id

        // one upsert under one id; returns was_inserted. No row back
        // = the vault guard refused the update: the host copy landed
        // but the gallery row is a vault row, and saying "uploaded"
        // would hide that. Fail loudly naming where it is — the
        // vault refusal is never repaired around.
        suspend fun insertOnce(insertId: String): Boolean {
            val (sql, params) = buildInsertUploadedItemQuery(
                id = insertId,
                title = title,
                fileName = fileName,
                mimeType = mimeType,
                sizeBytes = sizeBytes,
                isVideo = isVideo,
                teraboxPath = teraboxCopy?.teraboxPath ?: teraboxPath,
                teraboxFsId = teraboxCopy?.teraboxFsId ?: teraboxFsId,
                teraboxDirectUrl = teraboxCopy?.directUrl ?: teraboxDirectUrl,
                teraboxWatchUrl = teraboxCopy?.watchUrl ?: teraboxWatchUrl,
                thumbUrl = thumbUrl.ifEmpty { copies.firstOrNull { it.thumbUrl.isNotEmpty() }?.thumbUrl.orEmpty() },
                telegramFileId = telegramCopy?.fileId ?: telegramFileId,
                telegramMessageId = telegramCopy?.messageId ?: telegramMessageId,
                imgbbUrl = imgbbCopy?.url ?: imgbbUrl,
                imgbbDeleteUrl = imgbbCopy?.deleteUrl ?: imgbbDeleteUrl,
                imgbbThumbUrl = imgbbCopy?.thumbUrl ?: imgbbThumbUrl,
                imgbbDisplayUrl = imgbbCopy?.displayUrl ?: imgbbDisplayUrl,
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
                spzUrl = sceneCopy?.sceneSpzUrl ?: spzUrl,
                spzFileSize = spzFileSize,
                textureUrl = sceneCopy?.sceneTextureUrl ?: textureUrl,
                textureFileSize = textureFileSize,
                configJson = configJson,
                exifJson = exifJson,
                collectionId = collectionId,
                tags = tags,
            )
            val inserted = client().query(sql, params)
            val row = inserted.firstOrNull() ?: throw ImgVaultException(
                "The host copy landed, but this item's gallery row is in the " +
                    "Secret Vault — a plaintext upload must not overwrite it. " +
                    "Move it out of the vault, then retry.",
            )
            return row["was_inserted"].asBooleanOrFalse()
        }

        suspend fun verify(landedId: String): List<String> = landedRowMismatches(
            row = loadRowAny(landedId),
            expectedId = landedId,
            uploadedSha256 = sha256,
            uploadedSizeBytes = sizeBytes,
            copies = copies,
        )

        // the collection count moves only on the final VERIFIED
        // fresh row (parity #8): an updated existing row was already
        // counted when it landed, and an unverified first row that
        // the repair replaces must not count twice
        suspend fun finish(
            outcome: InsertUploadedOutcome,
            landedId: String,
            wasInserted: Boolean,
        ): InsertUploadedResult {
            if (wasInserted && !collectionId.isNullOrBlank()) {
                adjustCollectionCount(collectionId, 1)
            }
            return InsertUploadedResult(outcome = outcome, id = landedId)
        }

        val wasInserted = insertOnce(targetId)
        val mismatches = verify(targetId)
        if (mismatches.isEmpty()) {
            return@withContext finish(
                outcome = when {
                    differentContent ->
                        InsertUploadedOutcome.DIFFERENT_CONTENT_NEW_ITEM
                    wasInserted -> InsertUploadedOutcome.INSERTED
                    else -> InsertUploadedOutcome.UPDATED_EXISTING
                },
                landedId = targetId,
                wasInserted = wasInserted,
            )
        }

        // auto-repair ONCE: a fresh content-addressed row, then the
        // same verification. Still bad = throw naming the mismatch;
        // the queue fails instead of reporting a success the
        // gallery cannot show.
        Log.w(
            "ImgVault",
            "upload landing verification failed for $targetId: " +
                mismatches.joinToString("; ") + " — repairing once",
        )
        val repairCandidates = repairIdCandidates(targetId, sha256, seed)
        val repairExistingShaById = linkedMapOf<String, String?>()
        for (candidate in repairCandidates) {
            val existing = loadRowAny(candidate)?.existingIdentity()
            repairExistingShaById[candidate] = existing?.sha256
            if (existing == null || hashesCompatible(existing.sha256, sha256)) break
        }
        val repairId = chooseInsertId(repairCandidates, sha256, repairExistingShaById)
            ?: throw ImgVaultException(
                "The host copy landed, but the gallery row did not verify " +
                    "(${mismatches.joinToString("; ")}) and every repair " +
                    "row id already holds different content. The upload " +
                    "is not in the gallery — resolve it in Resolve, then retry.",
            )
        val repairWasInserted = insertOnce(repairId)
        val repairMismatches = verify(repairId)
        if (repairMismatches.isNotEmpty()) {
            throw ImgVaultException(
                "The host copy landed, but the gallery row did not verify " +
                    "(${mismatches.joinToString("; ")}), and the repair row " +
                    "$repairId did not verify either " +
                    "(${repairMismatches.joinToString("; ")}). The upload " +
                    "is not visible in the gallery — resolve it in Resolve, " +
                    "then retry.",
            )
        }
        finish(
            outcome = InsertUploadedOutcome.REPAIRED_NEW_ITEM,
            landedId = repairId,
            wasInserted = repairWasInserted,
        )
    }


    /**
     * Land one repaired host copy on an existing row (parity #14
     * missing-host retry): the copy's columns + extra_metadata
     * mirrors merge over the current row, everything else stays.
     * The row must still be live — a trashed/deleted row refuses
     * instead of resurrecting a copy onto it.
     */
    suspend fun updateHostCopy(
        itemId: String,
        copy: UploadedHostCopy,
        /**
         * Orphan-link recovery of a pending-upload reservation: the
         * pending flags clear in the same write that lands the copy,
         * so the row stops claiming "pending" while carrying links
         * (the extension's finalizeUploadedVideo rule).
         */
        clearPendingUpload: Boolean = false,
    ): MediaItem =
        withContext(Dispatchers.IO) {
            val current = loadRowAny(itemId)
                ?: throw ImgVaultException(
                    "That item is not in the gallery any more — the ${copy.hostKey} copy was uploaded but not recorded.",
                )
            if (current.deletedAt.isNotEmpty() || current.isVaulted) {
                throw ImgVaultException(
                    "That item is ${if (current.deletedAt.isNotEmpty()) "in trash" else "vaulted"} — " +
                        "the ${copy.hostKey} copy was not recorded on it.",
                )
            }
            val merged = mergeHostCopyExtra(current, copy)
            val mergedExtra = if (clearPendingUpload || isPendingUploadItem(current)) {
                withoutPendingUploadFlags(merged)
            } else {
                merged
            }
            val sets = mutableListOf<String>()
            val params = mutableListOf<JsonElement>(JsonPrimitive(itemId))
            fun bind(value: JsonElement): String {
                params += value
                return "$" + params.size
            }
            fun setText(column: String, value: String) {
                if (value.isNotEmpty()) sets += "$column = ${bind(JsonPrimitive(value))}"
            }
            when (copy.destination) {
                UploadDestination.PIXVID -> {
                    setText("pixvid_url", copy.url)
                    setText("pixvid_delete_url", copy.deleteUrl)
                }
                UploadDestination.IMGBB -> {
                    setText("imgbb_url", copy.url)
                    setText("imgbb_delete_url", copy.deleteUrl)
                    setText("imgbb_thumb_url", copy.thumbUrl)
                }
                UploadDestination.FILEMOON -> {
                    setText("filemoon_watch_url", copy.watchUrl)
                    setText("filemoon_direct_url", copy.directUrl)
                }
                UploadDestination.UDROP -> {
                    setText("udrop_watch_url", copy.watchUrl)
                    setText("udrop_direct_url", copy.directUrl)
                }
                else -> Unit
            }
            if (current.isScene) {
                // the single spz/texture columns keep the first copy;
                // per-host scene parts live in sceneFiles
                if (current.spzUrl.isEmpty()) setText("spz_url", copy.sceneSpzUrl)
                if (current.textureUrl.isEmpty()) setText("texture_url", copy.sceneTextureUrl)
            }
            sets += "extra_metadata = ${bind(JsonPrimitive(mergedExtra.toString()))}::jsonb"
            sets += "updated_at = now()"
            val sql = "update public.media_items set ${sets.joinToString(", ")} " +
                "where id = $1 and deleted_at is null returning id"
            val rows = client().query(sql, params)
            if (rows.isEmpty()) {
                throw ImgVaultException(
                    "The ${copy.hostKey} copy uploaded but the row left the gallery before it could be recorded.",
                )
            }
            loadItem(itemId) ?: current
        }

    /**
     * Remove one dead host-copy reference (parity #15 Resolve): the
     * host file is already gone/unreachable — this clears only the
     * DB reference (columns + nested entry + aliases + multi-links
     * + sceneFiles entry) so the item stops claiming a copy that
     * does not exist. Vault-blob references are never touched; a
     * trashed/vaulted row refuses instead of being edited through
     * the Resolve door. The reloaded item comes back.
     */
    suspend fun removeHostCopy(
        itemId: String,
        destination: UploadDestination,
    ): MediaItem = withContext(Dispatchers.IO) {
        val current = loadRowAny(itemId)
            ?: throw ImgVaultException("Item not found — it may already be deleted.")
        if (current.deletedAt.isNotEmpty()) {
            throw ImgVaultException("That item is in trash — restore it before removing host references.")
        }
        if (current.isVaulted) {
            throw ImgVaultException("Vaulted items keep no plaintext host copies to remove.")
        }
        val label = hostLabel(destination.hostKey)
        val scenePrimary = com.imgvault.app.data.scene.sceneHostKey(current) ==
            destination.hostKey
        val cleanedExtra = removeHostCopyExtra(
            current.extra, destination, clearSceneTopLevelIds = scenePrimary,
        )
        val sets = mutableListOf<String>()
        val params = mutableListOf<JsonElement>(JsonPrimitive(itemId))
        fun bind(value: JsonElement): String {
            params += value
            return "$" + params.size
        }
        fun blank(column: String) {
            sets += "$column = ${bind(JsonPrimitive(""))}"
        }
        when (destination) {
            UploadDestination.PIXVID -> {
                blank("pixvid_url")
                blank("pixvid_delete_url")
            }
            UploadDestination.IMGBB -> {
                blank("imgbb_url")
                blank("imgbb_delete_url")
                blank("imgbb_thumb_url")
            }
            UploadDestination.FILEMOON -> {
                blank("filemoon_watch_url")
                blank("filemoon_direct_url")
            }
            UploadDestination.UDROP -> {
                blank("udrop_watch_url")
                blank("udrop_direct_url")
            }
            else -> Unit
        }
        if (current.isScene) {
            // the single-host pointers named the removed copy; the
            // per-host sceneFiles entries that remain are the record
            val hostNeedle = when (destination) {
                UploadDestination.TERABOX -> "terabox.com"
                UploadDestination.TELEGRAM -> "t.me/"
                UploadDestination.UDROP -> "udrop.com"
                else -> ""
            }
            if (scenePrimary || (hostNeedle.isNotEmpty() &&
                    hostNeedle in current.spzUrl.lowercase())
            ) {
                blank("spz_url")
            }
            if (scenePrimary || (hostNeedle.isNotEmpty() &&
                    hostNeedle in current.textureUrl.lowercase())
            ) {
                blank("texture_url")
            }
        }
        sets += "extra_metadata = ${bind(JsonPrimitive(cleanedExtra.toString()))}::jsonb"
        sets += "updated_at = now()"
        val sql = "update public.media_items set ${sets.joinToString(", ")} " +
            "where id = ${'$'}1 and deleted_at is null returning id"
        val rows = client().query(sql, params)
        if (rows.isEmpty()) {
            throw ImgVaultException(
                "The $label reference was not removed — the item left the gallery while editing.",
            )
        }
        loadRowAny(itemId) ?: current
    }

    /**
     * Dismiss / un-dismiss a host-unsupported flag (parity #15,
     * Filemoon duration rejection): re-reads the fresh row so the
     * extra spread cannot clobber another host's links, writes the
     * flag with `dismissedAt` set/cleared, never deletes the key.
     */
    suspend fun setHostUnsupportedDismissed(
        itemId: String,
        destination: UploadDestination,
        dismissed: Boolean,
    ): MediaItem = withContext(Dispatchers.IO) {
        val current = loadRowAny(itemId)
            ?: throw ImgVaultException("Item not found — it may already be deleted.")
        if (current.deletedAt.isNotEmpty() || current.isVaulted) {
            throw ImgVaultException("That item is not in the gallery any more.")
        }
        val now = java.time.Instant.now().toString()
        val extra = hostUnsupportedDismissedExtra(current, destination, dismissed, now)
        val rows = client().query(
            "update public.media_items set extra_metadata = ${'$'}2::jsonb, updated_at = now() " +
                "where id = ${'$'}1 and deleted_at is null returning id",
            listOf(JsonPrimitive(itemId), JsonPrimitive(extra.toString())),
        )
        if (rows.isEmpty()) {
            throw ImgVaultException("The dismissal did not save — the item left the gallery.")
        }
        loadRowAny(itemId) ?: current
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
         * extra_metadata for an uploaded row (parity #7): built as a
         * real JSON object so EVERY landed host copy nests under
         * imageHosts/videoHosts — the old hand-built string repeated
         * the imageHosts/videoHosts keys per host, which a JSON
         * reader collapses to the last one. Top-level aliases ride
         * along for the readers that look there (extension shape).
         */
        fun buildUploadedExtra(
            copies: List<UploadedHostCopy>,
            isAudio: Boolean,
            ridesVideoHosts: Boolean,
            kind: String,
            fileName: String,
            thumbUrl: String,
        ): JsonObject {
            val imageHosts = linkedMapOf<String, JsonObject>()
            val videoHosts = linkedMapOf<String, JsonObject>()
            fun hostJson(copy: UploadedHostCopy): JsonObject = buildJsonObject {
                val watch = copy.watchUrl.ifEmpty { copy.url }
                if (watch.isNotEmpty()) {
                    put("url", watch)
                    put("watchUrl", watch)
                }
                if (copy.displayUrl.isNotEmpty()) put("displayUrl", copy.displayUrl)
                val direct = copy.directUrl.ifEmpty {
                    if (copy.destination == UploadDestination.TELEGRAM) watch else ""
                }
                if (direct.isNotEmpty()) put("directUrl", direct)
                if (copy.deleteUrl.isNotEmpty()) put("deleteUrl", copy.deleteUrl)
                if (copy.thumbUrl.isNotEmpty()) put("thumbnailUrl", copy.thumbUrl)
                if (copy.fileId.isNotEmpty()) put("fileId", copy.fileId)
                if (copy.messageId != 0L) put("messageId", copy.messageId.toString())
            }
            for (copy in copies) {
                val nested = hostJson(copy)
                when (copy.destination) {
                    UploadDestination.PIXVID, UploadDestination.IMGBB ->
                        imageHosts[copy.hostKey] = nested
                    UploadDestination.FILEMOON, UploadDestination.UDROP ->
                        videoHosts[copy.hostKey] = nested
                    UploadDestination.TERABOX, UploadDestination.TELEGRAM ->
                        if (ridesVideoHosts || kind == "scene") {
                            videoHosts[copy.hostKey] = nested
                        } else {
                            imageHosts[copy.hostKey] = nested
                        }
                }
            }
            return buildJsonObject {
                put("source", "android-share")
                if (isAudio) put("isAudio", true)
                for (copy in copies) {
                    when (copy.destination) {
                        UploadDestination.TERABOX -> {
                            if (copy.teraboxPath.isNotEmpty()) put("teraboxPath", copy.teraboxPath)
                            if (copy.teraboxFsId.isNotEmpty()) put("teraboxFsId", copy.teraboxFsId)
                            if (copy.directUrl.isNotEmpty()) put("teraboxDirectUrl", copy.directUrl)
                            if (copy.watchUrl.isNotEmpty()) {
                                put("teraboxWatchUrl", copy.watchUrl)
                                put("teraboxUrl", copy.watchUrl)
                            }
                        }
                        UploadDestination.TELEGRAM -> {
                            if (copy.fileId.isNotEmpty()) put("telegramFileId", copy.fileId)
                            if (copy.messageId != 0L) put("telegramMessageId", copy.messageId)
                            if (copy.watchUrl.isNotEmpty()) put("telegramWatchUrl", copy.watchUrl)
                            val direct = copy.directUrl.ifEmpty { copy.watchUrl }
                            if (direct.isNotEmpty()) put("telegramDirectUrl", direct)
                        }
                        UploadDestination.IMGBB -> {
                            if (copy.url.isNotEmpty()) put("imgbbUrl", copy.url)
                            if (copy.deleteUrl.isNotEmpty()) put("imgbbDeleteUrl", copy.deleteUrl)
                            if (copy.thumbUrl.isNotEmpty()) put("imgbbThumbUrl", copy.thumbUrl)
                        }
                        UploadDestination.PIXVID -> {
                            if (copy.url.isNotEmpty()) put("pixvidUrl", copy.url)
                            if (copy.deleteUrl.isNotEmpty()) put("pixvidDeleteUrl", copy.deleteUrl)
                            if (copy.thumbUrl.isNotEmpty()) put("pixvidThumbUrl", copy.thumbUrl)
                        }
                        UploadDestination.FILEMOON -> {
                            if (copy.watchUrl.isNotEmpty()) put("filemoonWatchUrl", copy.watchUrl)
                            if (copy.directUrl.isNotEmpty()) put("filemoonDirectUrl", copy.directUrl)
                            if (copy.fileId.isNotEmpty()) put("filemoonFileId", copy.fileId)
                        }
                        UploadDestination.UDROP -> {
                            if (copy.watchUrl.isNotEmpty()) put("udropWatchUrl", copy.watchUrl)
                            if (copy.directUrl.isNotEmpty()) put("udropDirectUrl", copy.directUrl)
                            if (copy.fileId.isNotEmpty()) put("udropFileId", copy.fileId)
                            if (copy.deleteUrl.isNotEmpty()) put("udropDeleteUrl", copy.deleteUrl)
                        }
                    }
                }
                if (thumbUrl.isNotEmpty()) put("thumbnailUrl", thumbUrl)
                if (imageHosts.isNotEmpty()) {
                    put("imageHosts", JsonObject(imageHosts))
                }
                if (videoHosts.isNotEmpty()) {
                    put("videoHosts", JsonObject(videoHosts))
                }
                val sceneCopies = copies.filter {
                    it.sceneSpzUrl.isNotEmpty() || it.sceneSpzFileId.isNotEmpty()
                }
                if (kind == "scene" && sceneCopies.isNotEmpty()) {
                    fun scenePart(fileId: String, messageId: Long, name: String): JsonObject =
                        buildJsonObject {
                            put("fileId", fileId)
                            put("filename", name)
                            if (messageId != 0L) put("messageId", messageId.toString())
                        }
                    put("sceneFiles", buildJsonObject {
                        put("host", sceneCopies.first().hostKey)
                        for (copy in sceneCopies) {
                            put(copy.hostKey, buildJsonObject {
                                put(
                                    "spz",
                                    scenePart(copy.sceneSpzFileId, copy.sceneSpzMessageId, fileName),
                                )
                                if (copy.sceneTextureUrl.isNotEmpty() ||
                                    copy.sceneTextureFileId.isNotEmpty()
                                ) {
                                    put(
                                        "texture",
                                        scenePart(
                                            copy.sceneTextureFileId,
                                            copy.sceneTextureMessageId,
                                            "texture.webp",
                                        ),
                                    )
                                }
                            })
                        }
                    })
                    val first = sceneCopies.first()
                    if (first.sceneSpzFileId.isNotEmpty()) {
                        put("sceneSpzFileId", first.sceneSpzFileId)
                    }
                    if (first.sceneTextureFileId.isNotEmpty()) {
                        put("sceneTextureFileId", first.sceneTextureFileId)
                    }
                }
            }
        }

        /** the old single-host insert params as a one-copy list */
        @Suppress("LongParameterList")
        fun legacyHostCopies(
            teraboxPath: String,
            teraboxFsId: String,
            teraboxDirectUrl: String,
            teraboxWatchUrl: String,
            thumbUrl: String,
            telegramFileId: String,
            telegramMessageId: Long,
            telegramDirectUrl: String,
            telegramWatchUrl: String,
            telegramThumbUrl: String,
            imgbbUrl: String,
            imgbbDeleteUrl: String,
            imgbbThumbUrl: String,
            imgbbDisplayUrl: String,
            pixvidUrl: String,
            pixvidDeleteUrl: String,
            pixvidDisplayUrl: String,
            filemoonWatchUrl: String,
            filemoonDirectUrl: String,
            filemoonFileId: String,
            udropWatchUrl: String,
            udropDirectUrl: String,
            udropFileId: String,
            udropDeleteUrl: String,
            spzUrl: String,
            textureUrl: String,
            sceneHostKey: String,
            sceneSpzFileId: String,
            sceneSpzMessageId: Long,
            sceneTextureFileId: String,
            sceneTextureMessageId: Long,
        ): List<UploadedHostCopy> {
            val copies = mutableListOf<UploadedHostCopy>()
            if (teraboxPath.isNotEmpty() || teraboxDirectUrl.isNotEmpty() ||
                teraboxWatchUrl.isNotEmpty()
            ) {
                copies += UploadedHostCopy(
                    destination = UploadDestination.TERABOX,
                    watchUrl = teraboxWatchUrl,
                    directUrl = teraboxDirectUrl,
                    thumbUrl = thumbUrl,
                    fileId = teraboxFsId,
                    teraboxPath = teraboxPath,
                    teraboxFsId = teraboxFsId,
                )
            }
            if (telegramFileId.isNotEmpty() || telegramWatchUrl.isNotEmpty() ||
                telegramDirectUrl.isNotEmpty()
            ) {
                copies += UploadedHostCopy(
                    destination = UploadDestination.TELEGRAM,
                    watchUrl = telegramWatchUrl,
                    directUrl = telegramDirectUrl,
                    thumbUrl = telegramThumbUrl,
                    fileId = telegramFileId,
                    messageId = telegramMessageId,
                )
            }
            if (imgbbUrl.isNotEmpty()) {
                copies += UploadedHostCopy(
                    destination = UploadDestination.IMGBB,
                    url = imgbbUrl,
                    directUrl = imgbbDisplayUrl,
                    displayUrl = imgbbDisplayUrl,
                    thumbUrl = imgbbThumbUrl,
                    deleteUrl = imgbbDeleteUrl,
                )
            }
            if (pixvidUrl.isNotEmpty()) {
                copies += UploadedHostCopy(
                    destination = UploadDestination.PIXVID,
                    url = pixvidUrl,
                    directUrl = pixvidDisplayUrl,
                    displayUrl = pixvidDisplayUrl,
                    deleteUrl = pixvidDeleteUrl,
                )
            }
            if (filemoonWatchUrl.isNotEmpty() || filemoonDirectUrl.isNotEmpty()) {
                copies += UploadedHostCopy(
                    destination = UploadDestination.FILEMOON,
                    watchUrl = filemoonWatchUrl,
                    directUrl = filemoonDirectUrl,
                    fileId = filemoonFileId,
                )
            }
            if (udropWatchUrl.isNotEmpty() || udropDirectUrl.isNotEmpty()) {
                copies += UploadedHostCopy(
                    destination = UploadDestination.UDROP,
                    watchUrl = udropWatchUrl,
                    directUrl = udropDirectUrl,
                    deleteUrl = udropDeleteUrl,
                    fileId = udropFileId,
                )
            }
            if (spzUrl.isNotEmpty() && sceneHostKey.isNotEmpty()) {
                val destination = copies.firstOrNull { it.hostKey == sceneHostKey }?.destination
                val sceneFields = UploadedHostCopy(
                    destination = destination
                        ?: com.imgvault.app.data.upload.destinationForHostKey(sceneHostKey)
                        ?: UploadDestination.TERABOX,
                    sceneSpzUrl = spzUrl,
                    sceneTextureUrl = textureUrl,
                    sceneSpzFileId = sceneSpzFileId,
                    sceneSpzMessageId = sceneSpzMessageId,
                    sceneTextureFileId = sceneTextureFileId,
                    sceneTextureMessageId = sceneTextureMessageId,
                )
                val index = copies.indexOfFirst { it.destination == sceneFields.destination }
                if (index >= 0) {
                    val old = copies[index]
                    copies[index] = old.copy(
                        sceneSpzUrl = sceneFields.sceneSpzUrl,
                        sceneTextureUrl = sceneFields.sceneTextureUrl,
                        sceneSpzFileId = sceneFields.sceneSpzFileId,
                        sceneSpzMessageId = sceneFields.sceneSpzMessageId,
                        sceneTextureFileId = sceneFields.sceneTextureFileId,
                        sceneTextureMessageId = sceneFields.sceneTextureMessageId,
                    )
                } else {
                    copies += sceneFields
                }
            }
            return copies
        }

        /**
         * Merge one repaired copy into the row's extra_metadata
         * (parity #14): the copy's aliases and nested host entry
         * land, every other key the row carries stays.
         */
        fun mergeHostCopyExtra(current: MediaItem, copy: UploadedHostCopy): JsonObject {
            val kind = current.mediaKind
            val fresh = buildUploadedExtra(
                copies = listOf(copy),
                isAudio = current.isAudio,
                ridesVideoHosts = current.isVideo || current.isAudio,
                kind = kind,
                fileName = current.fileName,
                thumbUrl = copy.thumbUrl,
            )
            val merged = current.extra.toMutableMap()
            for ((key, value) in fresh) {
                when (key) {
                    "source" -> Unit // keep the row's original source
                    "imageHosts", "videoHosts" -> {
                        val existing = merged[key].asJsonObjectOrEmpty().toMutableMap()
                        for ((host, link) in value.asJsonObjectOrEmpty()) {
                            existing[host] = link
                        }
                        merged[key] = JsonObject(existing)
                    }
                    "sceneFiles" -> {
                        val existing = merged[key].asJsonObjectOrEmpty().toMutableMap()
                        for ((host, parts) in value.asJsonObjectOrEmpty()) {
                            if (host == "host") {
                                if (existing["host"] == null) existing[host] = parts
                            } else {
                                existing[host] = parts
                            }
                        }
                        merged[key] = JsonObject(existing)
                    }
                    else -> merged[key] = value
                }
            }
            // a freshly landed copy supersedes stale multi-link
            // entries for the same host (Resolve re-upload / orphan
            // link): keeping them would resurrect the dead code in
            // the next integrity check's reference set
            merged.remove("${copy.hostKey}Links")
            return JsonObject(merged)
        }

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
                on conflict (id) do update set
                  kind = excluded.kind,
                  is_video = excluded.is_video,
                  is_link = false,
                  page_title = excluded.page_title,
                  file_name = excluded.file_name,
                  file_size = excluded.file_size,
                  file_type = excluded.file_type,
                  internal_added_timestamp = excluded.internal_added_timestamp,
                  creation_date = excluded.creation_date,
                  extra_metadata = media_items.extra_metadata || excluded.extra_metadata,
                  sha256 = excluded.sha256,
                  p_hash = excluded.p_hash,
                  a_hash = excluded.a_hash,
                  d_hash = excluded.d_hash,
                  width = excluded.width,
                  height = excluded.height,
                  source_image_url = excluded.source_image_url,
                  source_page_url = excluded.source_page_url,
                  duration = excluded.duration,
                  file_type_source = excluded.file_type_source,
                  creation_date_source = excluded.creation_date_source,
                  spz_url = excluded.spz_url,
                  spz_file_size = excluded.spz_file_size,
                  texture_url = excluded.texture_url,
                  texture_file_size = excluded.texture_file_size,
                  config_json = excluded.config_json,
                  exif_metadata = excluded.exif_metadata,
                  tags = excluded.tags,
                  collection_id = excluded.collection_id,
                  deleted_at = null
                where coalesce(lower(media_items.extra_metadata->>'isVaulted'), 'false')
                        not in ('true', '1', 'yes')
                returning id, (xmax = 0) as was_inserted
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
         * The Resolve fetch (parity #15): same columns as the
         * gallery, but NO deleted/vault filter — trash and
         * vault-hidden rows protect their host files from the
         * orphan list. System rows excluded with the correct
         * 11-char prefix (the older `left(id, 9)` filters elsewhere
         * never match `__imgvault_`).
         */
        val RESOLVE_SQL = """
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
            where left(id, 11) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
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
