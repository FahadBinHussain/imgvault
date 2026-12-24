package com.imgvault.app.data.vault

import android.content.Context
import android.util.Log
import com.imgvault.app.core.crypto.VaultCrypto
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.core.terabox.TeraBoxUploader
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.download.requireDownloadableContentType
import com.imgvault.app.data.download.requireDownloadedBytes
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultRepository
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.share.ShareLinksRepository
import com.imgvault.app.data.upload.ImgbbUploader
import com.imgvault.app.data.upload.VaultUploadRunner
import com.imgvault.app.data.upload.buildVaultMetadataJson
import com.imgvault.app.data.upload.probeVideoMetadata
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import javax.crypto.SecretKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Move a gallery item INTO the vault and a vault item OUT of it — the
 * impure runner. The row shapes live in [VaultMove] (pure, tested); this
 * class does the network + crypto + file work around them.
 *
 * Move-in (media): download the plaintext from its host, encrypt + upload
 * the IVG1 blob through [VaultUploadRunner.encryptAndUploadBlob] — the
 * SAME encrypt path the queue vault upload uses, never a second one —
 * then update the row (blank plaintext columns, vaulted) and snapshot a
 * preview best-effort. Move-in (link): encrypt the link metadata only,
 * blank the plaintext link fields, upload nothing.
 *
 * Move-out (media): decrypt the blob to a temp file (streaming, one chunk
 * at a time — a 700 MB video never sits in memory whole), re-upload the
 * plaintext to TeraBox (+ ImgBB for images when a key is configured),
 * restore the plaintext columns, clear every vault key, drop the stored
 * preview. Move-out (link): decrypt the metadata envelope and write the
 * plaintext link fields back, no re-upload.
 *
 * The vault must be UNLOCKED for either direction — a locked vault fails
 * loudly naming the lock, never a silent no-op. The Telegram bot token is
 * NOT set in the app and the vault is usually locked: these paths are
 * built, not live-tested — the phone check is still owed.
 *
 * Deliberate, loud deviations from the extension (see [VaultMove]):
 * move-out re-uploads to TeraBox only (+ ImgBB for images) — Filemoon /
 * uDrop have no Android uploaders; the encrypted blob copies are NOT
 * deleted on move-out, exactly like the extension's restore.
 */
class VaultMoveRunner(
    private val context: Context,
    private val galleryRepository: GalleryRepository,
    private val vaultRepository: VaultRepository,
    private val vaultUploadRunner: VaultUploadRunner,
    private val teraBoxUploader: TeraBoxUploader,
    private val teraBoxClient: TeraBoxClient,
    private val imgbbUploader: ImgbbUploader,
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
    private val shareLinksRepository: ShareLinksRepository? = null,
) {
    private val tag = "ImgVault"

    /**
     * Move one gallery item into the vault — same row, vaulted.
     * Returns loud partial-success warnings (picked legs that
     * failed while others landed); empty = every leg landed.
     */
    suspend fun moveToVault(
        itemId: String,
        selectedHosts: List<String>? = null,
    ): List<String> {
        val key = requireVaultUnlocked(vaultRepository.masterKey())
        val item = galleryRepository.loadRowAny(itemId)
            ?: throw ImgVaultException("Item not found.")
        if (item.isVaulted) {
            Log.d(tag, "vault move-in: $itemId is already vaulted")
            return emptyList()
        }
        if (item.isLink) {
            moveLinkToVault(item, key)
            return revokeShareLinks(item.id)
        }
        val warnings = moveMediaToVault(item, key, selectedHosts)
        return warnings + revokeShareLinks(item.id)
    }

    /**
     * A public link must not keep serving an item that just entered
     * the vault. Failure is a loud warning; the move itself stands
     * (web vault/move shape), and album snapshots containing the
     * item are revoked too.
     */
    private suspend fun revokeShareLinks(itemId: String): List<String> {
        val repository = shareLinksRepository ?: return emptyList()
        return try {
            repository.revokeLinksContainingItem(itemId)
            emptyList()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            listOf(
                "Moved to vault, but public share links containing this item could not be revoked: " +
                    (error.message ?: error::class.java.simpleName),
            )
        }
    }

    /** move one vault item out — same row, a gallery item again */
    suspend fun restoreFromVault(itemId: String) {
        val key = requireVaultUnlocked(vaultRepository.masterKey())
        val item = galleryRepository.loadRowAny(itemId)
            ?: throw ImgVaultException("Vault item not found.")
        if (!item.isVaulted) {
            Log.d(tag, "vault move-out: $itemId is not vaulted")
            return
        }
        if (item.encryptedMetadata.isEmpty()) {
            // Legacy flag-only vault item (2.12.82): no encrypted metadata
            // to decrypt, no blob to re-upload — the plaintext columns were
            // never blanked, so clearing the vault keys is the whole move.
            restoreLegacyFlagOnly(item)
            return
        }
        val meta = parseDecryptedMetadata(VaultCrypto.decryptMetadata(key, item.encryptedMetadata))
        val restored = restoredPlaintextFromMetadata(meta)
        if (restored.isLink) {
            galleryRepository.applyVaultMoveOut(item.id, restored, "{}")
            galleryRepository.deleteVaultPreview(item.id)
            Log.d(tag, "vault move-out: link $itemId restored from vault")
            return
        }
        restoreMedia(item, key, restored)
    }

    private suspend fun moveLinkToVault(item: MediaItem, key: SecretKey) {
        val encryptedMetadata = VaultCrypto.encryptMetadata(key, buildVaultLinkMetadataJson(item))
        galleryRepository.applyVaultMoveInLink(item.id, encryptedMetadata, Instant.now().toString())
        Log.d(tag, "vault move-in: link ${item.id} vaulted (metadata only, no blob)")
    }

    private suspend fun moveMediaToVault(
        item: MediaItem,
        key: SecretKey,
        selectedHosts: List<String>? = null,
    ): List<String> = withContext(Dispatchers.IO) {
        val preferred = settings.current().defaultVideoSource
        val sourceUrl = moveInSourceUrl(item, preferred)
            ?: throw ImgVaultException(
                "No source URL available to encrypt this item." +
                    (if (preferred.isNotBlank()) " Pick a host this item has a link on." else ""),
            )
        val plainFile = File(context.cacheDir, "vault-move-in-${item.id}.bin")
        try {
            downloadSource(item, sourceUrl, plainFile)
            val uploaded = vaultUploadRunner.encryptAndUploadBlob(
                file = plainFile,
                tempName = "vault-move-${item.id}",
                masterKey = key,
                caption = item.fileName,
                selectedHosts = selectedHosts,
                onProgress = {},
            )
            val isVideo = item.isVideo
            val isAudio = item.isAudio
            val probe = if (isVideo || isAudio) probeVideoMetadata(plainFile) else null
            val metadataJson = buildVaultMetadataJson(
                kind = when {
                    isAudio -> "audio"
                    isVideo -> "video"
                    else -> "image"
                },
                isVideo = isVideo,
                isAudio = isAudio,
                fileName = item.fileName,
                fileType = item.fileType.ifEmpty { if (isVideo) "video/mp4" else "image/jpeg" },
                sourcePageUrl = item.sourcePageUrl,
                creationDate = item.creationDate.ifEmpty { null },
                width = if (isVideo) probe?.width else item.width,
                height = if (isVideo) probe?.height else item.height,
                durationSec = probe?.durationSec,
                // the row's EXIF moves inside the encryption; the
                // move-in update blanks the plaintext column
                exifJson = item.exif.takeIf { it.isNotEmpty() }?.toString(),
            )
            val encryptedMetadata = VaultCrypto.encryptMetadata(key, metadataJson)
            val extraJson = buildMoveInVaultedExtra(
                encryptedMetadata = encryptedMetadata,
                encryptedMimeType = "application/octet-stream",
                encryptedFileName = uploaded.opaqueFileName,
                copies = uploaded.copies,
                vaultedAtIso = Instant.now().toString(),
            )
            galleryRepository.applyVaultMoveInMedia(item.id, uploaded.opaqueFileName, extraJson)
            // Preview snapshot — best effort, never fails the move: a
            // missing snapshot means on-demand derivation later.
            try {
                vaultUploadRunner.captureVaultSnapshot(plainFile, isVideo, key)?.let { previewB64 ->
                    galleryRepository.saveVaultPreview(item.id, previewB64)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(tag, "vault move-in: preview snapshot skipped for ${item.id}: ${error.message}")
            }
            // The extension blanks the links but never deletes the original
            // host copies — the plaintext files stay on their hosts,
            // unreferenced. Say so loudly instead of pretending they are gone.
            Log.d(tag, "vault move-in: ${item.id} vaulted (${uploaded.copies.map { it.host }}); " +
                "the original plaintext host copies were NOT deleted, only unlinked.")
            uploaded.legFailures
        } finally {
            plainFile.delete()
        }
    }

    private suspend fun restoreMedia(item: MediaItem, key: SecretKey, restored: RestoredPlaintext) =
        withContext(Dispatchers.IO) {
            val isVideo = item.isVideo || restored.fileType.startsWith("video/")
            val vaultItem = VaultItem(
                id = item.id,
                fileName = item.fileName,
                mimeType = item.encryptedMimeType.ifEmpty { "application/octet-stream" },
                sizeBytes = item.fileSize ?: 0L,
                hosts = item.vaultHosts,
                raw = item,
                isVideo = isVideo,
            )
            val source = vaultRepository.resolveVaultVideoSource(vaultItem)
            val plainFile = File(context.cacheDir, "vault-move-out-${item.id}.bin")
            try {
                FileOutputStream(plainFile).use { out ->
                    VaultPlaintextReader(http, source.blobUrl, key).copyAllTo(out)
                }
                // Re-upload the plaintext: TeraBox always, ImgBB for
                // images when a key is configured. At least one host must
                // take it, or the row stays vaulted — an un-vaulted row
                // with no playable URL is the "item vanished" bug (2.12.77).
                val failures = mutableListOf<String>()
                val terabox = runCatching {
                    teraBoxUploader.uploadFile(plainFile, restored.fileName.ifBlank { "restored" }, onProgress = { _, _ -> })
                }.onFailure { failures += "terabox: ${it.message}" }.getOrNull()
                val imgbb = if (!isVideo) {
                    val apiKey = settings.imgbbApiKey?.trim().orEmpty()
                    if (apiKey.isEmpty()) {
                        null
                    } else {
                        runCatching {
                            imgbbUploader.uploadImage(apiKey, plainFile) { _, _ -> }
                        }.onFailure { failures += "imgbb: ${it.message}" }.getOrNull()
                    }
                } else {
                    null
                }
                if (terabox == null && imgbb == null) {
                    throw ImgVaultException(
                        "Vault restore failed: no host took the plaintext — " + failures.joinToString("; "),
                    )
                }
                val hostExtra = buildRestoredHostExtra(isVideo, terabox, imgbb)
                galleryRepository.applyVaultMoveOut(item.id, restored, hostExtra)
                galleryRepository.deleteVaultPreview(item.id)
                // The encrypted blob copies are NOT deleted on move-out,
                // exactly like the extension's restore — the .bin files
                // stay on their hosts, unreferenced.
                Log.d(tag, "vault move-out: ${item.id} restored (${listOfNotNull(
                    terabox?.let { "terabox" },
                    imgbb?.let { "imgbb" },
                )}); the encrypted blob copies were NOT deleted, only unlinked.")
            } finally {
                plainFile.delete()
            }
        }

    private suspend fun restoreLegacyFlagOnly(item: MediaItem) {
        val restored = RestoredPlaintext(
            fileName = item.fileName,
            pageTitle = item.pageTitle,
            description = item.description,
            tags = item.tags,
            fileType = item.fileType,
            sourceImageUrl = item.sourceImageUrl,
            sourcePageUrl = item.sourcePageUrl,
            creationDate = item.creationDate.ifEmpty { null },
            width = item.width,
            height = item.height,
            durationSec = item.duration.toDoubleOrNull(),
            isLink = item.isLink,
            linkUrl = item.linkUrl,
            linkPreviewImageUrl = item.linkPreviewImageUrl,
            faviconUrl = item.faviconUrl,
            lastVisitedAt = null,
        )
        galleryRepository.applyVaultMoveOut(item.id, restored, "{}")
        galleryRepository.deleteVaultPreview(item.id)
        Log.d(tag, "vault move-out: legacy flag-only ${item.id} restored (no blob, no re-upload)")
    }

    /**
     * Download the plaintext source bytes to a file. A stored TeraBox
     * dlink expires in 8h — mint a fresh one from the blob file's fs_id
     * when the chosen source is a TeraBox link (same as the vault video
     * path); fall back to the stored link when that fails.
     */
    private suspend fun downloadSource(item: MediaItem, sourceUrl: String, dest: File) {
        var url = sourceUrl
        if (url.contains("terabox") && item.teraboxFsId.isNotEmpty()) {
            val fresh = runCatching { teraBoxClient.resolveDlink(item.teraboxFsId, "") }.getOrNull()
            if (!fresh.isNullOrEmpty()) {
                Log.d(tag, "vault move-in: minted a fresh terabox dlink for ${item.id}")
                url = fresh
            } else {
                Log.w(tag, "vault move-in: fresh terabox dlink failed for ${item.id} — using the stored link")
            }
        }
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ImgVaultException("GET $url failed (HTTP ${response.code}) — the source file could not be downloaded.")
            }
            val body = response.body ?: throw ImgVaultException("GET $url returned no body.")
            // A watch/download page must never be encrypted as if it
            // were the media file: that would blank the plaintext row
            // and vault an HTML page. Refuse before writing bytes.
            requireDownloadableContentType(
                response.header("Content-Type").orEmpty(),
                "vault source",
            )
            val copied = FileOutputStream(dest).use { out -> body.byteStream().copyTo(out) }
            requireDownloadedBytes(copied, "vault source")
        }
    }
}
