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
import kotlinx.coroutines.CancellationException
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
        val stored = queue.get(queueId)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Queued item is gone."))
        if (stored.status == UploadStatus.DONE) {
            // Payload was dropped on success by design — a stray
            // re-run must not read that as "queued file missing"
            // and re-download/re-upload a saved item.
            Log.w(tag, "upload worker: row already DONE, ignoring re-run for ${stored.fileName}")
            return@withContext Result.success()
        }
        val runId = inputData.getString(KEY_RUN_ID).orEmpty()
        if (runId.isNotEmpty() && stored.runId.isNotEmpty() && stored.runId != runId) {
            Log.w(tag, "upload worker: stale run ignored for ${stored.fileName}")
            return@withContext Result.success()
        }
        val now = System.currentTimeMillis()
        var item = stored.copy(
            runId = runId.ifEmpty { stored.runId },
            startedAtMs = now,
            heartbeatAtMs = now,
        )
        try {
            queue.updateIfRun(
                item.copy(status = UploadStatus.UPLOADING, progress = 0, error = ""),
                item.runId,
            )
            // Foreground promotion is protection against the OS
            // killing the upload, not a precondition for it. It used
            // to run BEFORE the UPLOADING write and outside the try:
            // a refused promotion (MIUI FGS limits) threw out of
            // doWork, WorkManager retried with backoff, and the row
            // sat QUEUED "Waiting" with live-looking work forever
            // (user bug, 1.0.86). Now the row shows Uploading first
            // and a refused promotion is logged loudly, upload goes on.
            runCatching { setForeground(getForegroundInfo(item)) }
                .onFailure {
                    Log.w(tag, "upload worker: foreground promotion refused for ${item.fileName}: ${it.message} — uploading without it")
                }
            var file: java.io.File? = queue.localFile(item)
            if (item.isLinkOnly) {
                throw ImgVaultException(
                    "This share was only a link (${item.sourceText.take(60)}) — " +
                        "no video or image could be extracted from it, so there is no file to upload. " +
                        "Share the file itself (or download it first) and try again.",
                )
            }
            if (file == null || !file.exists() || file.length() <= 0) {
                // The payload vanished (OS/storage cleaner purge of
                // filesDir, user bug 1.0.94: Instagram.png FAILED
                // forever, Retry re-ran the same missing file). The
                // row still carries the shared link and the picked
                // destinations, so re-download from the link —
                // labelled [re-download] — instead of dead-ending
                // at "Re-share it". No link = nothing to recover
                // from, fail loudly naming that.
                val link = extractFirstUrl(item.sourceText)
                if (link == null || uploadKindOf(item.mimeType, item.fileName) == UploadKind.SCENE) {
                    throw ImgVaultException(missingQueuedFileMessage(link != null))
                }
                Log.w(tag, "upload: queued file missing for ${item.fileName} — [re-download] from the shared link")
                ServiceLocator.uploadLogStore.appendQuietly(
                    uploadLogEntry(
                        item, UploadLogStatus.INFO,
                        "Queued file was missing — [re-download] from the shared link.",
                    ),
                )
                val files = try {
                    LinkMediaExtractor(applicationContext, ServiceLocator.http).extract(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw ImgVaultException(
                        "The queued file is missing and [re-download] from the shared " +
                            "link failed: ${e.message ?: e::class.java.simpleName}",
                    )
                }
                val first = files.first()
                val recovered = item.copy(
                    fileName = first.name,
                    localFileName = first.name,
                    mimeType = mimeForExtractedFile(first.name),
                    sizeBytes = first.length(),
                )
                queue.updateIfRun(recovered, item.runId)
                // the recovered file IS the upload now (1.0.101): the
                // local row must carry its name/mime/size, or the
                // gallery insert records the stale pre-purge values
                item = recovered
                // extra files from the same post become their own
                // rows and start with this row's picks, never
                // silently dropped
                for (extra in files.drop(1)) {
                    val extraRow = queue.addDownloadedFile(
                        extra, item.sourceApp, item.sourceText,
                        mimeForExtractedFile(extra.name),
                        item.effectiveDestinations.firstOrNull()
                            ?: extractedDefaultDestination(extra.name),
                        collectionId = item.collectionId,
                        collectionName = item.collectionName,
                        tags = item.tags,
                        destinations = item.effectiveDestinations,
                        batchId = item.batchId,
                    )
                    queue.startUpload(
                        extraRow,
                        extraRow.effectiveDestinations.first(),
                        extraRow.title,
                        uploadToVault = item.uploadToVault,
                        destinations = extraRow.effectiveDestinations,
                    )
                }
                file = first
            }
            val readyFile = file ?: throw ImgVaultException(missingQueuedFileMessage(false))
            // Per-host caps, BEFORE any byte is sent (the extension's
            // partitionHostsByUploadLimit): a host that cannot take this
            // file — over its cap, or the wrong kind — fails HERE with
            // the reason named, instead of the upload dying at the end
            // after the bytes went out. A host with no published cap
            // passes through and its own server rejection surfaces.
            val pickedKind = uploadKindOf(item.mimeType, item.fileName)
            // Multi-host partition (parity #7): hosts that cannot
            // take this kind, or whose published cap cannot take
            // this file, become named missing legs — the eligible
            // hosts still upload. Zero eligible legs fails loudly
            // in the upload itself, naming every reason.
            val kindPartition = if (item.uploadToVault) {
                DestinationKindPartition(item.effectiveDestinations, emptyList())
            } else {
                partitionDestinationsForKind(item.effectiveDestinations, pickedKind)
            }
            val legFailures = kindPartition.rejected.toMutableList()
            val eligibleDestinations = kindPartition.eligible.filter { destination ->
                try {
                    checkHostUploadLimit(destination, readyFile.length(), item.fileName, item.mimeType)
                    true
                } catch (e: Exception) {
                    legFailures += HostLegFailure(
                        destination,
                        e.message ?: e::class.java.simpleName,
                    )
                    false
                }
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
            val metadata = buildMetadata(readyFile, item, isVideo, probeDuration = kind == UploadKind.AUDIO)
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
                    val result = checkImageDuplicates(
                        metadata, existing,
                        excludeItemId = "android-share-${item.id}",
                    )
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
            val outcome = when {
                item.uploadToVault -> {
                    uploadToVault(queue, item, readyFile, title, metadata)
                    multiHostOutcome(item.effectiveDestinations, emptyList())
                }
                kind == UploadKind.SCENE -> uploadSceneMulti(
                    queue, item, readyFile, title, metadata,
                    eligibleDestinations, legFailures,
                )
                else -> uploadMultiHost(
                    queue, item, readyFile, title, metadata,
                    eligibleDestinations, legFailures,
                )
            }
            if (!outcome.succeeded) {
                throw ImgVaultException(outcome.failureLine)
            }
            // Land the new row in the gallery cache NOW (1.0.101), so
            // the item is in the grid when he opens it instead of
            // waiting for a resume/pull sync to notice. A sync failure
            // does not fail the upload — the row is in Neon — but it is
            // named in the queue result, never silent.
            var warningLine = outcome.warningLine
            if (!item.uploadToVault) {
                runCatching {
                    ServiceLocator.galleryRepository
                        .syncGallery(ServiceLocator.galleryCache)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    Log.w(
                        tag,
                        "upload done but gallery cache sync failed for " +
                            "${item.fileName}: ${error.message}",
                    )
                    warningLine = listOf(
                        warningLine,
                        "Saved — gallery refresh failed " +
                            "(${error.message ?: error::class.java.simpleName}), " +
                            "pull to refresh in the gallery",
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                }
            }
            val done = item.copy(
                status = UploadStatus.DONE,
                progress = 100,
                error = "",
                warning = warningLine,
                heartbeatAtMs = System.currentTimeMillis(),
                // DONE verification identity (1.0.104): the sweep
                // re-checks this exact row + hash on launch, so a
                // success the gallery cannot show never stands
                landedGalleryId = outcome.galleryId,
                landedSha256 = outcome.sha256,
                needsRepair = false,
            )
            queue.updateIfRun(done, item.runId)
            // the file now lives on the host — drop the local copy.
            // This is the ONLY worker path that deletes a payload:
            // FAILED/QUEUED rows keep theirs until success or the
            // user deletes the row (audit 2027-01-01).
            if (shouldDropPayloadAfterUpload(outcome.succeeded)) {
                queue.queueDir(item.id).deleteRecursively()
            }
            val where = if (item.uploadToVault) "secret vault" else outcome.landed.joinToString(",") { it.name.lowercase() }
            Log.d(tag, "upload done: ${item.fileName} -> $where")
            val landedHosts = if (item.uploadToVault) {
                uploadLogHosts(item)
            } else {
                outcome.landed.map { it.name.lowercase() }
            }
            ServiceLocator.uploadLogStore.appendQuietly(
                uploadLogEntry(
                    done,
                    if (warningLine.isBlank()) UploadLogStatus.SUCCESS else UploadLogStatus.WARNING,
                    if (warningLine.isBlank()) {
                        "Saved to ${landedHosts.joinToString(", ")}."
                    } else {
                        warningLine
                    },
                ).copy(hosts = landedHosts),
            )
            ServiceLocator.uploadNotifier.notifySuccess(
                queueId = item.id,
                itemId = if (item.uploadToVault) null else neonId(item.id),
                itemTitle = done.title.ifBlank { done.fileName },
                hosts = landedHosts,
                warning = warningLine,
            )
            Result.success()
        } catch (e: CancellationException) {
            // WorkManager REPLACE / process death is not an upload
            // failure. Leave the journal row for the recovery sweep
            // (or the newer run that replaced this one) and stop.
            Log.w(tag, "upload cancelled: ${item.fileName}")
            throw e
        } catch (e: Exception) {
            val message = e.message ?: e::class.java.simpleName
            Log.w(tag, "upload failed: ${item.fileName}: $message")
            val current = queue.get(item.id)
            if (current != null && item.runId.isNotEmpty() && current.runId != item.runId) {
                return@withContext Result.success()
            }
            // A duplicate block never retries — the file will not change —
            // and the row remembers it was a block so the queue can offer
            // "Upload anyway".
            if (e is DuplicateBlockedException) {
                val failed = item.copy(
                    status = UploadStatus.FAILED,
                    error = message,
                    duplicateBlocked = true,
                    heartbeatAtMs = System.currentTimeMillis(),
                )
                queue.updateIfRun(failed, item.runId)
                ServiceLocator.uploadLogStore.appendQuietly(
                    uploadLogEntry(failed, UploadLogStatus.FAILED, message),
                )
                ServiceLocator.uploadNotifier.notifyFailure(
                    item.id,
                    failed.title.ifBlank { failed.fileName },
                    uploadLogHosts(failed),
                    message,
                )
                return@withContext Result.failure(workDataOf(KEY_ERROR to message))
            }
            val retryable = isRetryable(e) && runAttemptCount < 2
            val failed = item.copy(
                status = if (retryable) UploadStatus.QUEUED else UploadStatus.FAILED,
                error = message,
                heartbeatAtMs = System.currentTimeMillis(),
            )
            queue.updateIfRun(failed, item.runId)
            ServiceLocator.uploadLogStore.appendQuietly(
                uploadLogEntry(
                    failed,
                    if (retryable) UploadLogStatus.RETRY else UploadLogStatus.FAILED,
                    if (retryable) "Temporary failure, retrying: $message" else message,
                ),
            )
            // a retryable failure (network / host 5xx) gets WorkManager
            // retries; a loud, permanent failure (bad session, over-cap
            // file) must NOT spin forever — the queue keeps it as FAILED
            // with the reason, and the user retries it by hand. Only the
            // terminal failure notifies.
            if (retryable) {
                Result.retry()
            } else {
                ServiceLocator.uploadNotifier.notifyFailure(
                    item.id,
                    failed.title.ifBlank { failed.fileName },
                    uploadLogHosts(failed),
                    message,
                )
                Result.failure(workDataOf(KEY_ERROR to message))
            }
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

    /**
     * Multi-host upload (parity #7): every eligible picked host
     * gets the file, one leg at a time; a failed leg is named and
     * the rest continue. The row inserts ONCE with every landed
     * copy. Partial success returns its warning; zero landed legs
     * returns the failure outcome for the caller to throw.
     */
    private suspend fun uploadMultiHost(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
        destinations: List<UploadDestination>,
        initialFailures: List<HostLegFailure>,
    ): MultiHostUploadOutcome {
        val failures = initialFailures.toMutableList()
        val copies = mutableListOf<UploadedHostCopy>()
        destinations.forEachIndexed { index, destination ->
            try {
                copies += uploadHostCopy(
                    destination = destination,
                    file = file,
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    title = title,
                    settings = ServiceLocator.settings,
                    http = ServiceLocator.http,
                    teraBoxUploader = ServiceLocator.teraBoxUploader,
                    onProgress = { uploaded, total ->
                        val legPct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
                        val pct = if (destinations.isEmpty()) 0
                        else ((index * 100 + legPct) / destinations.size)
                        runCatching { queue.updateProgress(item.id, item.runId, pct) }
                    },
                    onPhase = { phase ->
                        val current = queue.get(item.id)
                        runCatching {
                            queue.updateProgress(item.id, item.runId, current?.progress ?: 0, phase)
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += HostLegFailure(
                    destination,
                    e.message ?: e::class.java.simpleName,
                )
                Log.w(tag, "upload leg failed: ${item.fileName} -> $destination: ${e.message}")
            }
        }
        var note = ""
        var galleryId = ""
        if (copies.isNotEmpty()) {
            val landed = insertCopies(item, title, metadata, copies)
            note = galleryLandingNote(landed.outcome)
            galleryId = landed.id
        }
        return multiHostOutcome(
            copies.map { it.destination }, failures, note,
            galleryId = galleryId, sha256 = metadata.sha256,
        )
    }

    /** the one gallery insert for a multi-host upload */
    private suspend fun insertCopies(
        item: QueuedUpload,
        title: String,
        metadata: NewFileMetadata,
        copies: List<UploadedHostCopy>,
        spzFileSize: Long? = null,
        textureFileSize: Long? = null,
        configJson: String? = null,
    ): com.imgvault.app.data.InsertUploadedResult =
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = item.mimeType.startsWith("video/"),
            kind = uploadKindName(item),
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
            spzFileSize = spzFileSize,
            textureFileSize = textureFileSize,
            configJson = configJson,
            hostCopies = copies,
        )

    /** the registry kind name for a queued file's insert ("" = derive image/video) */
    private fun uploadKindName(item: QueuedUpload): String =
        when (uploadKindOf(item.mimeType, item.fileName)) {
            UploadKind.AUDIO -> "audio"
            UploadKind.SCENE -> "scene"
            else -> ""
        }

    /**
     * 3D scene multi-host upload (parity #1 + #7): the bundle to
     * every eligible 3D host (uDrop, TeraBox, Telegram), one row
     * carrying every landed copy in sceneFiles. A texture/config
     * part that vanished or does not parse fails the whole row
     * loudly before any leg — never a silently texture-less scene.
     */
    private suspend fun uploadSceneMulti(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
        metadata: NewFileMetadata,
        destinations: List<UploadDestination>,
        initialFailures: List<HostLegFailure>,
    ): MultiHostUploadOutcome {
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
        val failures = initialFailures.toMutableList()
        val copies = mutableListOf<UploadedHostCopy>()
        destinations.forEachIndexed { index, destination ->
            try {
                copies += uploadSceneHostCopy(
                    destination = destination,
                    spzFile = file,
                    spzFileName = item.fileName,
                    textureFile = textureFile,
                    textureFileName = item.bundleTextureFileName,
                    title = title,
                    settings = ServiceLocator.settings,
                    http = ServiceLocator.http,
                    teraBoxUploader = ServiceLocator.teraBoxUploader,
                    onProgress = { uploaded, total ->
                        val legPct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
                        val pct = if (destinations.isEmpty()) 0
                        else ((index * 100 + legPct) / destinations.size)
                        runCatching { queue.updateProgress(item.id, item.runId, pct) }
                    },
                    onPhase = { phase ->
                        val current = queue.get(item.id)
                        runCatching {
                            queue.updateProgress(item.id, item.runId, current?.progress ?: 0, phase)
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += HostLegFailure(
                    destination,
                    e.message ?: e::class.java.simpleName,
                )
                Log.w(tag, "scene upload leg failed: ${item.fileName} -> $destination: ${e.message}")
            }
        }
        var note = ""
        var galleryId = ""
        if (copies.isNotEmpty()) {
            val landed = insertCopies(
                item, title, metadata, copies,
                spzFileSize = file.length(),
                textureFileSize = textureFile?.length(),
                configJson = configJson,
            )
            note = galleryLandingNote(landed.outcome)
            galleryId = landed.id
        }
        return multiHostOutcome(
            copies.map { it.destination }, failures, note,
            galleryId = galleryId, sha256 = metadata.sha256,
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
            teraBoxUploader = ServiceLocator.teraBoxUploader,
            telegramUploader = TelegramUploader(ServiceLocator.http),
            settings = ServiceLocator.settings,
            udropUploader = UDropUploader(
                ServiceLocator.http,
                ServiceLocator.settings.udropKey1.orEmpty(),
                ServiceLocator.settings.udropKey2.orEmpty(),
            ),
        )
        runner.run(item, file, title, metadata, key) { pct ->
            runCatching { queue.updateProgress(item.id, item.runId, pct) }
        }
    }

    private fun isRetryable(e: Exception): Boolean =
        isRetryableUploadError(e.message.orEmpty() + " " + e::class.java.simpleName)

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
            .setContentText(
                listOfNotNull(item?.phase?.ifBlank { null }, item?.fileName)
                    .joinToString(" · ").ifBlank { "Shared file" },
            )
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            // determinate always (1.0.95): 0% + named phase is the
            // real state; indeterminate forever read as stuck
            .setProgress(100, item?.progress ?: 0, false)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_QUEUE_ID = "queue_id"
        const val KEY_RUN_ID = "run_id"
        const val KEY_ERROR = "error"
        private const val CHANNEL_ID = "imgvault_upload"
        private const val NOTIFICATION_ID = 1001

        /** unique work per queue item, so one item never uploads twice at once */
        fun uniqueName(queueId: String) = "upload-$queueId"

        /** a stable id for the Neon row, so a retried worker cannot double-insert */
        fun neonId(queueId: String) = "android-share-$queueId"
    }
}

/**
 * Network / host-5xx / timeout / TeraBox write-op shapes worth a
 * bounded WorkManager retry (runAttemptCount caps it in the
 * worker). 1.0.94: precreate failures joined — a token-shaped or
 * transient precreate rejection that survived the in-leg refresh
 * retry gets the worker-level retry instead of instant FAILED.
 * Anything else is permanent and fails loudly at once.
 */
fun isRetryableUploadError(message: String): Boolean {
    val m = message.lowercase()
    // verification wall / dead login need the user, not a spin (1.0.95)
    if ("security verification" in m || "not logged in" in m) return false
    return listOf(
        "timeout", "timed out", "unable to resolve", "connection", "reset",
        "502", "503", "504",
        "precreate", "got no answer", "locateupload", "stalled",
    ).any { it in m }
}

/**
 * Payload retention: the local copy drops only when a host copy
 * landed. A failed or partial-no-land upload keeps the payload so
 * Retry uploads the same file; the only other delete is the user
 * removing the row (UploadQueue.remove). Settings Clear cache
 * never touches upload-queue (AppCache audit, 1.0.94).
 */
fun shouldDropPayloadAfterUpload(outcomeSucceeded: Boolean): Boolean =
    outcomeSucceeded

/**
 * How the gallery row landed, named in the queue result (1.0.101,
 * extended 1.0.103): an updated existing row says so, different
 * content landing as its own item says so, and a verification
 * repair says so — none of them merge silently behind "Uploaded".
 */
fun galleryLandingNote(
    outcome: com.imgvault.app.data.InsertUploadedOutcome,
): String = when (outcome) {
    com.imgvault.app.data.InsertUploadedOutcome.INSERTED -> ""
    com.imgvault.app.data.InsertUploadedOutcome.UPDATED_EXISTING ->
        "Already in the gallery — existing item updated and moved to the top"
    com.imgvault.app.data.InsertUploadedOutcome.DIFFERENT_CONTENT_NEW_ITEM ->
        "Different content than the earlier item — added as a new gallery item"
    com.imgvault.app.data.InsertUploadedOutcome.REPAIRED_NEW_ITEM ->
        "Gallery row did not verify — added as a new gallery item"
}

/** the missing-payload failure, naming whether recovery exists (1.0.94) */
fun missingQueuedFileMessage(hasSharedLink: Boolean): String =
    if (hasSharedLink) {
        "The queued file is missing — tap Retry and it re-downloads from the shared link."
    } else {
        "The queued file is missing and this row has no shared link to " +
            "re-download from — re-share the file."
    }
