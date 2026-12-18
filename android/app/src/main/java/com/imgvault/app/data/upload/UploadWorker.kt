package com.imgvault.app.data.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.ImgVaultException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The upload itself — runs in WorkManager, not in the app process.
 *
 * This is what makes an upload survive Xiaomi (and every other vendor
 * that kills background apps): WorkManager owns the job, and the worker
 * runs as a FOREGROUND service (a persistent notification the system
 * cannot silently kill), so leaving the app — or the app being killed —
 * does not stop the upload. The queue file + the DataStore record are
 * the durable state: if the worker itself is ever killed mid-upload,
 * the item stays QUEUED/UPLOADING with its file intact and can be
 * retried from the queue screen — nothing is lost, nothing is half
 * uploaded and forgotten.
 *
 * One worker per item (unique work per queue id). A retry (WorkManager
 * backoff) re-runs the whole upload for that item — the TeraBox
 * precreate is idempotent enough for a re-run (a rapid-upload hit just
 * returns the existing file), and the Neon insert is keyed by the queue
 * id so a second run cannot double-insert.
 */
class UploadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val tag = "ImgVault"

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val queueId = inputData.getString(KEY_QUEUE_ID).orEmpty()
        if (queueId.isEmpty()) return@withContext Result.failure()
        val queue = ServiceLocator.uploadQueue
        val item = queue.get(queueId)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Queued item is gone."))
        setForeground(getForegroundInfo(item))
        try {
            queue.update(item.copy(status = UploadStatus.UPLOADING, progress = 0, error = ""))
            val file = queue.localFile(item)
            if (item.isLinkOnly) {
                throw ImgVaultException(
                    "This share was only a link (${item.sourceText.take(60)}) — " +
                        "no video or image could be extracted from it, so there is no file to upload. " +
                        "Share the file itself (or download it first) and try again.",
                )
            }
            if (file == null || !file.exists() || file.length() <= 0) {
                throw ImgVaultException("The queued file is missing — it may have been cleared. Re-share it.")
            }
            // Per-host caps, BEFORE any byte is sent (the extension's
            // partitionHostsByUploadLimit): a host that cannot take this
            // file — over its cap, or the wrong kind — fails HERE with
            // the reason named, instead of the upload dying at the end
            // after the bytes went out. A host with no published cap
            // passes through and its own server rejection surfaces.
            if (!item.uploadToVault) {
                // Kind guard (1.0.70): a host picked before a link
                // extraction revealed the real kind (audio picked
                // ImgBB while the kind was unknown) fails HERE with
                // the reason named — never uploads to a host that
                // cannot take the file.
                val pickedKind = uploadKindOf(item.mimeType, item.fileName)
                if (!hostSupportsKind(item.destination, pickedKind)) {
                    throw ImgVaultException(
                        "${item.destination.name.lowercase()} cannot take ${pickedKind.article} — " +
                            "open the queue row and pick a host that can.",
                    )
                }
                checkHostUploadLimit(item.destination, file.length(), item.fileName, item.mimeType)
            }
            // Duplicate check — the extension's rule, same thresholds: block
            // the upload when the file (or a visually identical image) is
            // already in the gallery or trash, unless the user tapped
            // "Upload anyway" on the failed row. Vault uploads skip it:
            // the extension's vault path has no dup check either, and the
            // encrypted blob is opaque — a re-uploaded file is a second
            // vault item, not a gallery duplicate.
            // The kind foundation (1.0.69): audio and scene are
            // first-class kinds, decided by mime/name through the
            // one capability list — never collapsed to image.
            val kind = uploadKindOf(item.mimeType, item.fileName)
            val isVideo = kind == UploadKind.VIDEO
            val metadata = buildMetadata(file, item, isVideo, probeDuration = kind == UploadKind.AUDIO)
            if (!item.ignoreDuplicate && !item.uploadToVault) {
                val existing = ServiceLocator.galleryRepository.getAllForDuplicateCheck()
                if (isVideo || kind == UploadKind.AUDIO || kind == UploadKind.SCENE) {
                    val match = findVideoDuplicate(
                        metadata,
                        existing,
                        excludeItemId = "android-share-${item.id}",
                    )
                    if (match != null) throw DuplicateBlockedException(buildVideoDuplicateError(match))
                } else {
                    val result = checkImageDuplicates(metadata, existing)
                    if (result.isDuplicate) throw DuplicateBlockedException(buildDuplicateError(result))
                }
                Log.d(tag, "duplicate check: no duplicate for ${item.fileName} (vs ${existing.size} items)")
            }
            val title = item.title.ifBlank { item.fileName.substringBeforeLast('.') }
            if (kind == UploadKind.SCENE && item.uploadToVault) {
                // scene vaulting is unbuilt on every platform — fail
                // loudly instead of encrypting a scene into a shape
                // nothing can open.
                throw ImgVaultException(
                    "3D scenes cannot go into the Secret Vault yet (not built on any platform). " +
                        "Turn the vault toggle off and pick uDrop, TeraBox or Telegram.",
                )
            }
            if (item.uploadToVault) {
                uploadToVault(queue, item, file, title, metadata)
            } else if (kind == UploadKind.SCENE) {
                uploadScene(queue, item, file, title, metadata)
            } else {
                when (item.destination) {
                    UploadDestination.TERABOX -> uploadToTeraBox(queue, item, file, title, metadata)
                    UploadDestination.TELEGRAM -> uploadToTelegram(queue, item, file, title, metadata)
                    UploadDestination.IMGBB -> uploadToImgbb(queue, item, file, title, metadata)
                    UploadDestination.PIXVID -> uploadToPixvid(queue, item, file, title, metadata)
                    UploadDestination.FILEMOON -> uploadToFilemoon(queue, item, file, title, metadata)
                    UploadDestination.UDROP -> uploadToUdrop(queue, item, file, title, metadata)
                }
            }
            queue.update(item.copy(status = UploadStatus.DONE, progress = 100, error = ""))
            // the file now lives on the host — drop the local copy
            queue.queueDir(item.id).deleteRecursively()
            val where = if (item.uploadToVault) "secret vault" else item.destination.name.lowercase()
            Log.d(tag, "upload done: ${item.fileName} -> $where")
            Result.success()
        } catch (e: Exception) {
            val message = e.message ?: e::class.java.simpleName
            Log.w(tag, "upload failed: ${item.fileName}: $message")
            // A duplicate block never retries — the file will not change —
            // and the row remembers it was a block so the queue can offer
            // "Upload anyway".
            if (e is DuplicateBlockedException) {
                queue.update(item.copy(status = UploadStatus.FAILED, error = message, duplicateBlocked = true))
                return@withContext Result.failure(workDataOf(KEY_ERROR to message))
            }
            queue.update(item.copy(status = UploadStatus.FAILED, error = message))
            // a retryable failure (network / host 5xx) gets one WorkManager
            // retry; a loud, permanent failure (bad session, over-cap file)
            // must NOT spin forever — the queue keeps it as FAILED with the
            // reason, and the user retries it by hand.
            if (isRetryable(e)) Result.retry() else Result.failure(workDataOf(KEY_ERROR to message))
        }
    }

    /**
     * The duplicate-check metadata for this file: SHA-256 always, the
     * three perceptual hashes + dimensions for images only (the extension
     * never perceptual-hashes a video either). The reel's page URL rides
     * along as the source page, so a re-shared reel matches by URL too.
     *
     * Videos also carry the header probe (1.0.50) — duration + dimensions
     * — which the gallery insert stores, and the file's own date, which
     * the insert stores as creation_date with its source named.
     */
    private fun buildMetadata(
        file: java.io.File,
        item: QueuedUpload,
        isVideo: Boolean,
        probeDuration: Boolean = false,
    ): NewFileMetadata {
        val sha = sha256Hex(file)
        var pHash = ""
        var aHash = ""
        var dHash = ""
        var width = 0
        var height = 0
        var durationSec: Double? = null
        if (isVideo || probeDuration) {
            // audio probes duration the same way (MediaMetadataRetriever
            // reads song headers too) — the tile/detail duration pill
            val probe = probeVideoMetadata(file)
            if (probe == null) {
                Log.w(tag, "upload: media probe found no width/height/duration for ${file.name} — gallery row will carry nulls")
            }
            width = probe?.width ?: 0
            height = probe?.height ?: 0
            durationSec = probe?.durationSec
        } else if (item.mimeType.startsWith("image/")) {
            val hashes = imageHashes(file)
            if (hashes != null) {
                pHash = hashes.pHash
                aHash = hashes.aHash
                dHash = hashes.dHash
                width = hashes.width
                height = hashes.height
            }
        }
        // EXIF at intake (parity #38): images only, shared file and
        // downloaded image alike — both land here as a local file.
        // A video's container metadata is not EXIF and the extension
        // never stores it as such.
        val exifJson = if (item.mimeType.startsWith("image/")) extractExifJson(file) else null
        val pageUrl = item.sourceText.trim().takeIf { isRealHttpUrl(it) }.orEmpty()
        // the extension's creation-date priority: EXIF's own date
        // beats the file's mtime, and the source column names which
        val exifDate = exifCreationDate(exifJson)
        return NewFileMetadata(
            sha256 = sha,
            pHash = pHash,
            aHash = aHash,
            dHash = dHash,
            width = width,
            height = height,
            fileSize = file.length(),
            fileName = item.fileName,
            sourceImageUrl = "",
            sourcePageUrl = pageUrl,
            isVideo = isVideo,
            durationSec = durationSec,
            fileTypeSource = item.mimeTypeSource,
            creationDate = exifDate?.first
                ?: java.time.Instant.ofEpochMilli(file.lastModified()).toString(),
            creationDateSource = exifDate?.let { "EXIF ${it.second}" } ?: "OS lastModified",
            exifJson = exifJson,
        )
    }

    private suspend fun uploadToTeraBox(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val uploader = com.imgvault.app.core.terabox.TeraBoxUploader(
            ServiceLocator.teraBoxClient,
            ServiceLocator.http,
        )
        val result = uploader.uploadFile(file, item.fileName) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = item.mimeType.startsWith("video/"),
            kind = uploadKindName(item),
            teraboxPath = result.path,
            teraboxFsId = result.fsId,
            teraboxDirectUrl = result.dlink,
            teraboxWatchUrl = "https://www.terabox.com/main?category=all&path=${result.path}",
            thumbUrl = result.thumbUrl,
            sha256 = metadata.sha256,
            pHash = metadata.pHash,
            aHash = metadata.aHash,
            dHash = metadata.dHash,
            width = metadata.width,
            height = metadata.height,
            sourcePageUrl = metadata.sourcePageUrl,
            durationSec = metadata.durationSec,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
        )
    }

    /**
     * Telegram: mp4 goes out as sendVideo with the public CDN hotlink
     * nested under `extra_metadata.videoHosts.telegram` (the
     * extension's shape — a top-level-only URL is invisible to the
     * grid); everything else goes as sendDocument under the 20 MB
     * getFile gate (enforced in the uploader + the pre-flight check
     * above). The method is picked from the file itself, never a
     * silent fallback.
     */
    private suspend fun uploadToTelegram(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val settings = ServiceLocator.settings
        val token = settings.telegramBotToken
            ?: throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        val channel = settings.telegramChannel
            ?: throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        val result = TelegramUploader(ServiceLocator.http).upload(
            token = token,
            channelId = channel,
            file = file,
            fileName = item.fileName,
            mimeType = item.mimeType,
            caption = title,
        ) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = item.mimeType.startsWith("video/"),
            kind = uploadKindName(item),
            telegramFileId = result.fileId,
            telegramMessageId = result.messageId,
            telegramDirectUrl = result.directUrl,
            telegramWatchUrl = result.watchUrl,
            telegramThumbUrl = result.thumbUrl,
            sha256 = metadata.sha256,
            pHash = metadata.pHash,
            aHash = metadata.aHash,
            dHash = metadata.dHash,
            width = metadata.width,
            height = metadata.height,
            sourcePageUrl = metadata.sourcePageUrl,
            durationSec = metadata.durationSec,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
        )
    }

    /**
     * ImgBB (1.0.46): the extension's image host. The key lives in
     * Settings (SecureStore) — the app ships with zero secrets, so a
     * missing key fails loudly naming the field instead of posting
     * without one. ImgBB caps at 32 MB (enforced in the uploader).
     */
    private suspend fun uploadToImgbb(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val apiKey = ServiceLocator.settings.imgbbApiKey
            ?: throw ImgVaultException("No ImgBB API key is configured — add it in Settings.")
        val result = ImgbbUploader(ServiceLocator.http).uploadImage(apiKey, file) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = false,
            imgbbUrl = result.url,
            imgbbDeleteUrl = result.deleteUrl,
            imgbbThumbUrl = result.thumbUrl,
            imgbbDisplayUrl = result.displayUrl,
            sha256 = metadata.sha256,
            pHash = metadata.pHash,
            aHash = metadata.aHash,
            dHash = metadata.dHash,
            width = metadata.width,
            height = metadata.height,
            sourcePageUrl = metadata.sourcePageUrl,
            durationSec = metadata.durationSec,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
        )
    }

    /**
     * Pixvid: the extension's other image host (the modal offers it for
     * images only). The key lives in Settings (SecureStore) — the app
     * ships with zero secrets, so a missing key fails loudly naming
     * the field instead of posting without one. Links nest under
     * `extra_metadata.imageHosts.pixvid`, like ImgBB — a top-level
     * pixvidUrl alone is invisible to the grid.
     */
    private suspend fun uploadToPixvid(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val apiKey = ServiceLocator.settings.pixvidApiKey
            ?: throw ImgVaultException("No Pixvid API key is configured — add it in Settings.")
        val result = PixvidUploader(ServiceLocator.http, apiKey).uploadImage(file, item.fileName) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = false,
            pixvidUrl = result.url,
            pixvidDeleteUrl = result.deleteUrl,
            pixvidDisplayUrl = result.displayUrl,
            sha256 = metadata.sha256,
            pHash = metadata.pHash,
            aHash = metadata.aHash,
            dHash = metadata.dHash,
            width = metadata.width,
            height = metadata.height,
            sourcePageUrl = metadata.sourcePageUrl,
            durationSec = metadata.durationSec,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
        )
    }

    /**
     * Filemoon: the extension's default video host (GET the upload
     * server, then POST the file; watch + direct URLs from the
     * filecode). The key lives in Settings (SecureStore) — a missing
     * key fails loudly naming the field. Links nest under
     * `extra_metadata.videoHosts.filemoon`, like TeraBox — a top-level
     * filemoonWatchUrl alone is invisible to the grid.
     *
     * The Filemoon account is DISABLED (restore appeal pending) — this
     * is the port, never exercised live while the account stays down.
     */
    private suspend fun uploadToFilemoon(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val apiKey = ServiceLocator.settings.filemoonApiKey
            ?: throw ImgVaultException("No Filemoon API key is configured — add it in Settings.")
        val result = FilemoonUploader(ServiceLocator.http, apiKey).uploadVideo(file, item.fileName) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = true,
            filemoonWatchUrl = result.watchUrl,
            filemoonDirectUrl = result.directUrl,
            sha256 = metadata.sha256,
            pHash = metadata.pHash,
            aHash = metadata.aHash,
            dHash = metadata.dHash,
            width = metadata.width,
            height = metadata.height,
            sourcePageUrl = metadata.sourcePageUrl,
            durationSec = metadata.durationSec,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
        )
    }

    /**
     * uDrop: the extension's video host (API v2 — authorize with key1 +
     * key2, upload, then the direct URL). Both keys live in Settings
     * (SecureStore) — a missing one fails loudly naming the field.
     * Links nest under `extra_metadata.videoHosts.udrop`, like TeraBox.
     */
    private suspend fun uploadToUdrop(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val key1 = ServiceLocator.settings.udropKey1
            ?: throw ImgVaultException("No uDrop key 1 is configured — add it in Settings.")
        val key2 = ServiceLocator.settings.udropKey2
            ?: throw ImgVaultException("No uDrop key 2 is configured — add it in Settings.")
        val result = UDropUploader(ServiceLocator.http, key1, key2).uploadVideo(file, item.fileName) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = item.mimeType.startsWith("video/"),
            kind = uploadKindName(item),
            udropWatchUrl = result.watchUrl,
            udropDirectUrl = result.directUrl,
            sha256 = metadata.sha256,
            pHash = metadata.pHash,
            aHash = metadata.aHash,
            dHash = metadata.dHash,
            width = metadata.width,
            height = metadata.height,
            sourcePageUrl = metadata.sourcePageUrl,
            durationSec = metadata.durationSec,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
        )
    }

    /** the registry kind name for a queued file's insert ("" = derive image/video) */
    private fun uploadKindName(item: QueuedUpload): String =
        when (uploadKindOf(item.mimeType, item.fileName)) {
            UploadKind.AUDIO -> "audio"
            UploadKind.SCENE -> "scene"
            else -> ""
        }

    /**
     * 3D scene upload (parity #1): the .spz (plus texture .webp /
     * config .json when the bundle carried them) to the picked 3D
     * host — uDrop, TeraBox or Telegram, the capability list's
     * scene legs. The row is the extension's scene shape: kind
     * `scene`, spz/texture/config columns, sceneFiles ids in extra.
     * A host that cannot take a scene fails HERE with the reason
     * named; a texture/config part that vanished from the queue
     * dir fails loudly too — never a silently texture-less scene.
     */
    private suspend fun uploadScene(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        if (!hostSupportsKind(item.destination, UploadKind.SCENE)) {
            throw ImgVaultException(
                "${item.destination.name.lowercase()} cannot take a 3D scene — " +
                    "pick uDrop, TeraBox or Telegram in the queue.",
            )
        }
        val dir = queue.queueDir(item.id)
        val textureFile = item.bundleTextureFileName.takeIf { it.isNotEmpty() }
            ?.let { java.io.File(dir, it) }
        if (textureFile != null && (!textureFile.exists() || textureFile.length() <= 0)) {
            throw ImgVaultException(
                "The scene texture (${item.bundleTextureFileName}) is missing from the queue — re-share the bundle.",
            )
        }
        var configJson: String? = null
        if (item.bundleConfigFileName.isNotEmpty()) {
            val configFile = java.io.File(dir, item.bundleConfigFileName)
            if (!configFile.exists() || configFile.length() <= 0) {
                throw ImgVaultException(
                    "The scene config (${item.bundleConfigFileName}) is missing from the queue — re-share the bundle.",
                )
            }
            configJson = flattenSceneConfigJson(configFile.readText())
                ?: throw ImgVaultException(
                    "The scene config (${item.bundleConfigFileName}) is not valid JSON — fix it and re-share the bundle.",
                )
        }
        fun progress(part: Int, parts: Int): suspend (Long, Long) -> Unit = { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = ((part * 100 + pct) / parts))) }
        }
        val parts = if (textureFile != null) 2 else 1
        var spzUrl = ""
        var textureUrl = ""
        var spzFileId = ""
        var textureFileId = ""
        var spzMessageId = 0L
        var textureMessageId = 0L
        var teraboxPath = ""
        var teraboxFsId = ""
        var teraboxDirectUrl = ""
        var teraboxWatchUrl = ""
        var udropWatchUrl = ""
        var udropDirectUrl = ""
        var telegramFileId = ""
        var telegramMessageId = 0L
        when (item.destination) {
            UploadDestination.UDROP -> {
                val key1 = ServiceLocator.settings.udropKey1
                    ?: throw ImgVaultException("No uDrop key 1 is configured — add it in Settings.")
                val key2 = ServiceLocator.settings.udropKey2
                    ?: throw ImgVaultException("No uDrop key 2 is configured — add it in Settings.")
                val uploader = UDropUploader(ServiceLocator.http, key1, key2)
                val spz = uploader.uploadVideo(file, item.fileName, progress(0, parts))
                spzUrl = spz.directUrl.ifEmpty { spz.watchUrl }
                spzFileId = spz.fileId
                udropWatchUrl = spz.watchUrl
                udropDirectUrl = spz.directUrl
                if (textureFile != null) {
                    val texture = uploader.uploadVideo(
                        textureFile, item.bundleTextureFileName, progress(1, parts),
                    )
                    textureUrl = texture.directUrl.ifEmpty { texture.watchUrl }
                    textureFileId = texture.fileId
                }
            }
            UploadDestination.TERABOX -> {
                val uploader = com.imgvault.app.core.terabox.TeraBoxUploader(
                    ServiceLocator.teraBoxClient,
                    ServiceLocator.http,
                )
                val spz = uploader.uploadFile(file, item.fileName, progress(0, parts))
                spzUrl = spz.dlink
                spzFileId = spz.fsId
                teraboxPath = spz.path
                teraboxFsId = spz.fsId
                teraboxDirectUrl = spz.dlink
                teraboxWatchUrl = "https://www.terabox.com/main?category=all&path=${spz.path}"
                if (textureFile != null) {
                    val texture = uploader.uploadFile(
                        textureFile, item.bundleTextureFileName, progress(1, parts),
                    )
                    textureUrl = texture.dlink
                    textureFileId = texture.fsId
                }
            }
            UploadDestination.TELEGRAM -> {
                val token = ServiceLocator.settings.telegramBotToken
                    ?: throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
                val channel = ServiceLocator.settings.telegramChannel
                    ?: throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
                val uploader = TelegramUploader(ServiceLocator.http)
                val spz = uploader.upload(
                    token = token,
                    channelId = channel,
                    file = file,
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    caption = title,
                    onProgress = progress(0, parts),
                )
                // telegram has no public direct column for documents —
                // the post page is the stored URL, the ids in
                // sceneFiles are the durable handle (extension shape)
                spzUrl = spz.watchUrl
                spzFileId = spz.fileId
                spzMessageId = spz.messageId
                telegramFileId = spz.fileId
                telegramMessageId = spz.messageId
                if (textureFile != null) {
                    val texture = uploader.upload(
                        token = token,
                        channelId = channel,
                        file = textureFile,
                        fileName = item.bundleTextureFileName,
                        mimeType = "image/webp",
                        caption = "$title texture",
                        onProgress = progress(1, parts),
                    )
                    textureUrl = texture.watchUrl
                    textureFileId = texture.fileId
                    textureMessageId = texture.messageId
                }
            }
            else -> throw ImgVaultException(
                "${item.destination.name.lowercase()} cannot take a 3D scene — " +
                    "pick uDrop, TeraBox or Telegram in the queue.",
            )
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = false,
            kind = "scene",
            teraboxPath = teraboxPath,
            teraboxFsId = teraboxFsId,
            teraboxDirectUrl = teraboxDirectUrl,
            teraboxWatchUrl = teraboxWatchUrl,
            telegramFileId = telegramFileId,
            telegramMessageId = telegramMessageId,
            udropWatchUrl = udropWatchUrl,
            udropDirectUrl = udropDirectUrl,
            sha256 = metadata.sha256,
            sourcePageUrl = metadata.sourcePageUrl,
            fileTypeSource = metadata.fileTypeSource,
            creationDate = metadata.creationDate,
            creationDateSource = metadata.creationDateSource,
            exifJson = metadata.exifJson,
            collectionId = item.collectionId.ifBlank { null },
            tags = item.tags,
            spzUrl = spzUrl,
            spzFileSize = file.length(),
            textureUrl = textureUrl,
            textureFileSize = textureFile?.length(),
            configJson = configJson,
            sceneHostKey = item.destination.hostKey,
            sceneSpzFileId = spzFileId,
            sceneSpzMessageId = spzMessageId,
            sceneTextureFileId = textureFileId,
            sceneTextureMessageId = textureMessageId,
        )
    }

    /**
     * The vault save: encrypt the file into an IVG1 blob, upload the
     * opaque `.bin` to the vault hosts and save the row with the
     * ciphertext metadata. The vault must be unlocked — the master key
     * lives only in memory, so a worker in a fresh process (app killed)
     * fails loudly here instead of saving an undecryptable row.
     */
    private suspend fun uploadToVault(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
    ) {
        val key = ServiceLocator.vaultRepository.masterKey()
            ?: throw ImgVaultException(
                "Secret Vault is locked — unlock it in the Vault tab first, then retry this upload.",
            )
        val runner = VaultUploadRunner(
            context = applicationContext,
            galleryRepository = ServiceLocator.galleryRepository,
            teraBoxUploader = com.imgvault.app.core.terabox.TeraBoxUploader(
                ServiceLocator.teraBoxClient,
                ServiceLocator.http,
            ),
            telegramUploader = TelegramUploader(ServiceLocator.http),
            settings = ServiceLocator.settings,
            udropUploader = UDropUploader(
                ServiceLocator.http,
                ServiceLocator.settings.udropKey1.orEmpty(),
                ServiceLocator.settings.udropKey2.orEmpty(),
            ),
        )
        runner.run(item, file, title, metadata, key) { pct ->
            runCatching { queue.update(item.copy(progress = pct)) }
        }
    }

    /** network / host-5xx / timeout: worth one retry. Anything else is permanent. */
    private fun isRetryable(e: Exception): Boolean {
        val message = (e.message.orEmpty() + " " + e::class.java.simpleName).lowercase()
        return listOf("timeout", "timed out", "unable to resolve", "connection", "reset", "502", "503", "504")
            .any { it in message }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val itemId = inputData.getString(KEY_QUEUE_ID).orEmpty()
        val item = runCatching { ServiceLocator.uploadQueue.get(itemId) }.getOrNull()
        return getForegroundInfo(item)
    }

    private fun getForegroundInfo(item: QueuedUpload?): ForegroundInfo {
        val context = applicationContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ImgVault uploads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shows while a shared file is uploading." }
            manager.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Uploading to ImgVault")
            .setContentText(item?.fileName ?: "Shared file")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setProgress(100, item?.progress ?: 0, item?.progress == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_QUEUE_ID = "queue_id"
        const val KEY_ERROR = "error"
        private const val CHANNEL_ID = "imgvault_upload"
        private const val NOTIFICATION_ID = 1001

        /** unique work per queue item, so one item never uploads twice at once */
        fun uniqueName(queueId: String) = "upload-$queueId"

        /** a stable id for the Neon row, so a retried worker cannot double-insert */
        fun neonId(queueId: String) = "android-share-$queueId"
    }
}
