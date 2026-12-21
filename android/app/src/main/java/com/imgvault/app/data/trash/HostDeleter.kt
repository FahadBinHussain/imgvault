package com.imgvault.app.data.trash

import android.util.Log
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.FilemoonUploader
import com.imgvault.app.data.upload.TelegramUploader
import com.imgvault.app.data.upload.UDropUploader
import com.imgvault.app.data.upload.VaultBlobCopy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/** a host delete failed in a way that must keep the row in trash */
class HostDeleteException(message: String) : Exception(message)

/**
 * Removes an item's host copies before the Neon row is dropped.
 *
 * Order mirrors the extension's `permanentlyDeleteItem` (`background.js`):
 * vault blobs first, then the Telegram posts, then ImgBB (fail-closed),
 * then Pixvid (best-effort), then the Filemoon / uDrop gallery copies
 * by API (parity #10/#11 — the shared plan in
 * `packages/shared/galleryHostDeletes.js`), then the TeraBox gallery
 * copy — which the extension's trash flow skips entirely (audit P0 #3)
 * and Android does not. A failure THROWS, so the row (and its host ids)
 * survive in trash and the user can retry after fixing the host or
 * credentials — a blob is never orphaned silently. The only things that
 * do NOT throw are the copies no delete call can reach (a Filemoon /
 * uDrop / TeraBox copy with no stored id): those come back as warnings
 * the trash screen shows, and the row delete still goes ahead —
 * trapping a row forever on an unlocatable file would be worse than a
 * named warning.
 *
 * Telegram's 48h window: the extension asks the native host (Telethon)
 * whether a refused post is actually gone; Android has no native host, so
 * a "message can't be deleted" throws and the row stays, with the message
 * telling the user to delete the post in the channel and retry.
 */
class HostDeleter(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
    private val terabox: TeraBoxClient,
    /**
     * Labelled 2nd method when a needed secret is missing locally:
     * fill blank settings fields from the cloud row the extension
     * writes (`SettingsSync.pullMissing`). Returns filled field
     * keys. Default: no pull (tests / unwired callers).
     */
    private val pullMissingSettings: suspend () -> List<String> = { emptyList() },
) {
    /** last [pullMissingSettings] attempt — a batch retries at most once a minute */
    @Volatile
    private var lastPullAttemptMs: Long = 0L
    private val tag = "ImgVault"
    private val json = Json { ignoreUnknownKeys = true }
    private val telegram = TelegramUploader(http)

    /**
     * Delete every host copy of [item]. Returns the manual warnings
     * (copies with no stored id) for the UI to show.
     * Throws [HostDeleteException] on any fail-closed host failure — the
     * caller must keep the row in trash then.
     */
    suspend fun deleteForItem(item: MediaItem): List<String> {
        val plan = TrashLogic.hostPlan(item)
        val warnings = plan.manualWarnings.toMutableList()
        if (TrashLogic.wasVaultItem(item)) {
            deleteVaultBlobs(item, plan)
        }
        for (messageId in plan.telegramMessageIds) {
            deleteTelegramPost(messageId)
        }
        plan.imgbbDeleteUrl?.let { deleteFromImgbb(it) }
        plan.pixvidDeleteUrl?.let { deleteFromPixvid(it) }
        plan.filemoonFilecode?.let { deleteFilemoonCopy(it) }
        plan.udropFileId?.let { deleteUdropCopy(it) }
        deleteTeraBoxCopy(item, plan)
        return warnings
    }

    /**
     * Filemoon gallery copy by filecode (parity #10). Fail-closed like
     * the web/extension executor: a copy WITH an id but no API key
     * throws (the key is fixable in Settings, the filecode dies with
     * the row), and an API failure throws with the server's message.
     */
    private suspend fun deleteFilemoonCopy(filecode: String) {
        val apiKey = settings.filemoonApiKey?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            throw HostDeleteException(
                "Filemoon API key not configured (Settings → Filemoon) — " +
                    "item kept in trash so the filecode is not lost.",
            )
        }
        try {
            FilemoonUploader(http, apiKey).deleteFile(filecode)
        } catch (error: Exception) {
            throw HostDeleteException(
                "Gallery host delete failed on filemoon: ${error.message ?: error::class.java.simpleName}. " +
                    "Item kept in trash — fix the host issue and retry.",
            )
        }
        Log.i(tag, "filemoon file $filecode deleted")
    }

    /** uDrop gallery copy by file id (parity #11) — same fail-closed rule. */
    private suspend fun deleteUdropCopy(fileId: String) {
        val key1 = settings.udropKey1?.trim().orEmpty()
        val key2 = settings.udropKey2?.trim().orEmpty()
        if (key1.isEmpty() || key2.isEmpty()) {
            throw HostDeleteException(
                "uDrop API keys not configured (Settings → uDrop) — " +
                    "item kept in trash so the file id is not lost.",
            )
        }
        try {
            UDropUploader(http, key1, key2).deleteFile(fileId)
        } catch (error: Exception) {
            throw HostDeleteException(
                "Gallery host delete failed on udrop: ${error.message ?: error::class.java.simpleName}. " +
                    "Item kept in trash — fix the host issue and retry.",
            )
        }
        Log.i(tag, "udrop file $fileId deleted")
    }

    /**
     * uDrop vault blob by file id (parity #11). The vault rule differs
     * from the gallery rule: a missing id THROWS (the blob is the only
     * copy of encrypted data), and so do missing keys — the old
     * "Android stores no uDrop keys" message was stale; the keys live
     * in Settings like every other host's.
     */
    private suspend fun deleteUdropVaultBlob(fileId: String) {
        if (fileId.isEmpty()) {
            throw HostDeleteException(
                "Vault blob on uDrop has no encryptedBlobFileId — the blob cannot be " +
                    "located. Item kept in trash.",
            )
        }
        val key1 = settings.udropKey1?.trim().orEmpty()
        val key2 = settings.udropKey2?.trim().orEmpty()
        if (key1.isEmpty() || key2.isEmpty()) {
            throw HostDeleteException(
                "Vault blob lives on uDrop and the uDrop API keys are not configured " +
                    "(Settings → uDrop). Item kept in trash — add the keys and retry.",
            )
        }
        try {
            UDropUploader(http, key1, key2).deleteFile(fileId)
        } catch (error: Exception) {
            throw HostDeleteException(
                "Vault blob delete failed on udrop: ${error.message ?: error::class.java.simpleName}. " +
                    "Item kept in trash — fix the host issue and retry.",
            )
        }
        Log.i(tag, "udrop vault blob $fileId deleted")
    }

    private suspend fun deleteVaultBlobs(item: MediaItem, plan: TrashLogic.HostPlan) {
        val copies = plan.vaultBlobCopies
        if (copies.isNotEmpty()) {
            // Every stored copy goes — a two-host vault item must not
            // orphan the second copy when the row is deleted.
            for (copy in copies) deleteVaultBlobCopy(copy, item.encryptedFileName)
            return
        }
        // Legacy rows (no copies list): the single primary-host path.
        when (plan.vaultBlobHost) {
            "terabox" -> {
                val fsId = plan.vaultBlobFsId
                    ?: TeraBoxClient.fsIdFromUrl(item.encryptedBlobUrl)
                if (fsId.isEmpty()) {
                    throw HostDeleteException(
                        "Vault blob has no fs_id (no encryptedBlobFileId, no ?fid= in the blob URL) — " +
                            "the TeraBox copy cannot be located. Item kept in trash.",
                    )
                }
                val path = terabox.filePathStrict(fsId, item.encryptedFileName)
                if (path == null) {
                    Log.w(tag, "vault blob fs_id $fsId is nowhere on the TeraBox account — already deleted, no host cleanup needed")
                    return
                }
                deleteTeraBoxPath(path)
            }
            "telegram" -> {
                val messageId = plan.vaultBlobMessageId
                    ?: throw HostDeleteException(
                        "Vault blob has no encryptedBlobMessageId — the Telegram post cannot be located. Item kept in trash.",
                    )
                deleteTelegramPost(messageId)
            }
            "udrop" -> deleteUdropVaultBlob(item.encryptedBlobFileId.trim())
            null -> {
                // wasVaultItem() is true but no host is named and no blob
                // URL is stored (a flag-only vault move): nothing to clean.
            }
            else -> throw HostDeleteException(
                "Vault blob host '${plan.vaultBlobHost}' is not one the app can delete from. Item kept in trash.",
            )
        }
    }

    /** One stored vault copy — the fs_id / message id live on the copy itself. */
    private suspend fun deleteVaultBlobCopy(copy: VaultBlobCopy, opaqueFileName: String) {
        when (copy.host.lowercase()) {
            "terabox" -> {
                val fsId = copy.encryptedBlobFileId.ifEmpty {
                    TeraBoxClient.fsIdFromUrl(copy.encryptedBlobUrl)
                }
                if (fsId.isEmpty()) {
                    throw HostDeleteException(
                        "Vault blob (TeraBox) has no fs_id (no encryptedBlobFileId, no ?fid= in the blob URL) — " +
                            "the TeraBox copy cannot be located. Item kept in trash.",
                    )
                }
                val path = terabox.filePathStrict(fsId, opaqueFileName)
                if (path == null) {
                    Log.w(tag, "vault blob fs_id $fsId is nowhere on the TeraBox account — already deleted, no host cleanup needed")
                    return
                }
                deleteTeraBoxPath(path)
            }
            "telegram" -> {
                val messageId = copy.encryptedBlobMessageId.ifEmpty {
                    throw HostDeleteException(
                        "Vault blob (Telegram) has no encryptedBlobMessageId — the Telegram post cannot be located. Item kept in trash.",
                    )
                }
                deleteTelegramPost(messageId)
            }
            "udrop" -> deleteUdropVaultBlob(copy.encryptedBlobFileId.trim())
            else -> throw HostDeleteException(
                "Vault blob host '${copy.host}' is not one the app can delete from. Item kept in trash.",
            )
        }
    }

    private suspend fun deleteTelegramPost(messageId: String) {
        var token = settings.telegramBotToken?.trim().orEmpty()
        var channel = settings.telegramChannel?.trim().orEmpty()
        if (token.isEmpty() || channel.isEmpty()) {
            // The token lives in the cloud settings row the extension
            // writes; a phone that never tapped Sync now must not
            // dead-end here. Fill blank fields from the cloud
            // (labelled 2nd method, never overwrites a set field).
            val now = System.currentTimeMillis()
            if (now - lastPullAttemptMs > 60_000L) {
                lastPullAttemptMs = now
                runCatching { pullMissingSettings() }
                    .onSuccess { filled ->
                        Log.w(
                            tag,
                            "[settings-pull] telegram credentials missing locally — " +
                                "filled from cloud settings: ${filled.ifEmpty { listOf("nothing") }}",
                        )
                    }
                    .onFailure {
                        Log.w(tag, "[settings-pull] cloud settings pull failed: ${it.message}")
                    }
                token = settings.telegramBotToken?.trim().orEmpty()
                channel = settings.telegramChannel?.trim().orEmpty()
            }
        }
        if (token.isEmpty() || channel.isEmpty()) {
            throw HostDeleteException(
                "Telegram post delete needs the bot token and channel " +
                    "(missing ${if (token.isEmpty()) "telegramBotToken" else "telegramChannel"}; " +
                    "the cloud settings row did not have it either). " +
                    "Fix: Settings → Cloud sync → Sync now, or paste it in " +
                    "Settings → Telegram. Item kept in trash so the message ids are not lost.",
            )
        }
        val id = messageId.toLongOrNull()
            ?: throw HostDeleteException("Telegram message id '$messageId' is not a number. Item kept in trash.")
        when (val result = telegram.deleteMessage(token, channel, id)) {
            TelegramDeleteOutcome.Deleted -> Log.i(tag, "telegram post $messageId deleted from the channel")
            TelegramDeleteOutcome.AlreadyGone -> Log.w(tag, "telegram post $messageId already gone from the channel — releasing the row")
            TelegramDeleteOutcome.CantDelete48h -> throw HostDeleteException(
                "Telegram post $messageId is older than the bot's 48h delete window and still exists — " +
                    "delete the post in the channel, then retry. Item kept in trash.",
            )
            is TelegramDeleteOutcome.Failed -> throw HostDeleteException(
                "Telegram post delete failed for message $messageId: ${result.detail}. " +
                    "Item kept in trash — fix the issue and retry (if the post predates Telegram's bot-delete window, delete it manually in the channel, then retry).",
            )
        }
    }

    /**
     * The extension's `deleteFromImgbb` (`storage.js:2239`): the upload
     * response's delete URL carries id + hash in its path; those post to
     * the ImgBB JSON endpoint (ibb.co first, imgbb.com as fallback). A
     * direct GET of the delete URL only loads a confirmation page and
     * proves nothing, so it never counts as a delete.
     */
    private suspend fun deleteFromImgbb(deleteUrl: String) {
        val parts = runCatching { java.net.URL(deleteUrl).path.split("/").filter { it.isNotEmpty() } }.getOrNull()
        val imageId = parts?.getOrNull(0).orEmpty()
        val imageHash = parts?.getOrNull(1).orEmpty()
        if (imageId.isEmpty() || imageHash.isEmpty()) {
            throw HostDeleteException("ImgBB delete URL could not be parsed ($deleteUrl). Item kept in trash so the delete URL is not lost.")
        }
        if (postImgbbDelete("https://ibb.co/json", imageId, imageHash)) return
        if (postImgbbDelete("https://imgbb.com/json", imageId, imageHash)) return
        // Last resort, unverified by design: loading the delete URL shows
        // the confirmation page but never deletes — it only gets logged.
        runCatching {
            val req = Request.Builder().url(deleteUrl).get().build()
            http.newCall(req).execute().use { it.body?.string() }
        }
        Log.w(tag, "imgbb direct delete URL loaded, but deletion was not verified")
        throw HostDeleteException("ImgBB deletion failed; keeping item in trash so the delete URL is not lost.")
    }

    /** one ImgBB JSON-endpoint delete attempt — true only on a confirmed delete */
    private suspend fun postImgbbDelete(endpoint: String, imageId: String, imageHash: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val body = FormBody.Builder()
                    .add("pathname", "/$imageId/$imageHash")
                    .add("action", "delete")
                    .add("delete", "image")
                    .add("from", "resource")
                    .add("deleting[id]", imageId)
                    .add("deleting[hash]", imageHash)
                    .build()
                val req = Request.Builder().url(endpoint).post(body).build()
                val text = http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(tag, "imgbb delete endpoint $endpoint returned ${resp.code}")
                        return@withContext false
                    }
                    resp.body?.string().orEmpty()
                }
                if (text.isBlank()) return@withContext true
                val payload = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                    ?: return@withContext true // not JSON — the extension reads that as success
                if (payload["error"] != null) {
                    val message = payload["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
                        ?: payload["error"]?.jsonPrimitive?.content
                        ?: "ImgBB delete endpoint rejected request"
                    Log.w(tag, "imgbb delete endpoint $endpoint rejected: $message")
                    return@withContext false
                }
                if (payload["status_txt"]?.jsonPrimitive?.content == "error") {
                    Log.w(tag, "imgbb delete endpoint $endpoint status_txt=error")
                    return@withContext false
                }
                val status = payload["status_code"]?.jsonPrimitive?.content?.toIntOrNull()
                    ?: payload["status"]?.jsonPrimitive?.content?.toIntOrNull()
                if (status != null && status >= 400) {
                    Log.w(tag, "imgbb delete endpoint $endpoint status=$status")
                    return@withContext false
                }
                true
            } catch (e: Exception) {
                Log.w(tag, "imgbb delete endpoint $endpoint failed: ${e.message}")
                false
            }
        }

    /** Pixvid delete is best-effort on both sides — it never blocks the row delete */
    private suspend fun deleteFromPixvid(deleteUrl: String) = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(deleteUrl).get().build()
            http.newCall(req).execute().use { it.body?.string() }
            Log.i(tag, "pixvid delete URL fetched (best-effort)")
        } catch (e: Exception) {
            Log.w(tag, "pixvid deletion failed (best-effort, row delete continues): ${e.message}")
        }
    }

    private suspend fun deleteTeraBoxCopy(item: MediaItem, plan: TrashLogic.HostPlan) {
        val path = plan.teraboxPath
        if (path != null) {
            deleteTeraBoxPath(path)
            return
        }
        val fsId = plan.teraboxFsId
            ?: plan.teraboxDlink?.let { TeraBoxClient.fsIdFromUrl(it) }.orEmpty()
        if (fsId.isEmpty()) return // no locatable copy — the plan already warned
        val resolved = terabox.filePathStrict(fsId, item.fileName)
        if (resolved == null) {
            Log.w(tag, "terabox fs_id $fsId is nowhere on the account — already deleted, no host cleanup needed")
            return
        }
        deleteTeraBoxPath(resolved)
    }

    private suspend fun deleteTeraBoxPath(path: String) {
        when (val result = terabox.deleteFile(path)) {
            TeraBoxDeleteOutcome.Deleted -> Log.i(tag, "terabox $path deleted (moved to recycle bin)")
            TeraBoxDeleteOutcome.AlreadyGone -> Log.w(tag, "terabox $path already gone — releasing the row")
            is TeraBoxDeleteOutcome.Failed -> throw HostDeleteException(
                "TeraBox delete failed for $path: ${result.detail}. Item kept in trash.",
            )
        }
    }
}
