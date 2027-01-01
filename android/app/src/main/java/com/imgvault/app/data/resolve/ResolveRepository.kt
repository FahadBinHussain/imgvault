package com.imgvault.app.data.resolve

import android.content.Context
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.trash.TelegramDeleteOutcome
import com.imgvault.app.data.trash.TeraBoxDeleteOutcome
import com.imgvault.app.data.upload.FilemoonUploader
import com.imgvault.app.data.upload.MissingHostRetryRunner
import com.imgvault.app.data.upload.TelegramFileProbe
import com.imgvault.app.data.upload.TelegramPostProbe
import com.imgvault.app.data.upload.TelegramUploader
import com.imgvault.app.data.upload.UDropUploader
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadedHostCopy
import com.imgvault.app.data.upload.buildUdropDirectUrl
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.isNumericTelegramChannel
import com.imgvault.app.data.upload.telegramPostPageUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** one completed host check plus the fresh row snapshot it judged */
data class ResolveCheckOutcome(
    val result: ResolveHostResult,
    val allItems: List<MediaItem>,
)

/**
 * Host-integrity Resolve, network/action half (parity #15).
 *
 * Every check loads FRESH rows (gallery + vault + trash) before
 * listing the host — a stale snapshot manufactures false orphans.
 * Listing failures throw and report nothing. Orphan deletes
 * re-read the DB and re-prove the file is still unreferenced
 * before the host delete call (fail-closed; the extension trusts
 * the stale check on most hosts). Secrets ride only in request
 * headers/bodies/paths the host API demands — never in messages.
 */
class ResolveRepository(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
    private val gallery: GalleryRepository,
    private val teraBoxClient: TeraBoxClient,
) {
    private val telegram = TelegramUploader(http)

    suspend fun check(
        destination: UploadDestination,
        onProgress: (String) -> Unit = {},
    ): ResolveCheckOutcome {
        onProgress("Loading fresh library rows…")
        val allItems = gallery.loadResolveRows()
        val result = when (destination) {
            UploadDestination.TERABOX -> checkTeraBox(allItems, onProgress)
            UploadDestination.UDROP -> checkUdrop(allItems, onProgress)
            UploadDestination.FILEMOON -> checkFilemoon(allItems, onProgress)
            UploadDestination.TELEGRAM -> checkTelegram(allItems, onProgress)
            UploadDestination.IMGBB, UploadDestination.PIXVID ->
                checkProbedImageHost(destination, allItems, onProgress)
        }
        return ResolveCheckOutcome(result = result, allItems = allItems)
    }

    private suspend fun checkTeraBox(
        allItems: List<MediaItem>,
        onProgress: (String) -> Unit,
    ): ResolveHostResult {
        val listed = teraBoxClient.listAllFilesStrict(onProgress).map { file ->
            ResolveHostFile(
                destination = UploadDestination.TERABOX,
                id = file.fsId,
                name = file.name,
                sizeBytes = file.sizeBytes,
                path = file.path,
                folder = file.folder,
                thumbUrl = file.bestThumb,
            )
        }
        return classifyListedHost(
            destination = UploadDestination.TERABOX,
            allItems = allItems,
            listed = listed,
            orphanNote = "Orphans are root-folder only: ImgVault uploads land in " +
                "the TeraBox root, so files in other folders belong to another " +
                "tool and never get a delete or Add to gallery button here.",
        )
    }

    private suspend fun checkUdrop(
        allItems: List<MediaItem>,
        onProgress: (String) -> Unit,
    ): ResolveHostResult {
        val key1 = settings.udropKey1?.trim().orEmpty()
        val key2 = settings.udropKey2?.trim().orEmpty()
        if (key1.isEmpty() || key2.isEmpty()) {
            throw ImgVaultException("uDrop API keys are not configured. Add them in Settings → uDrop.")
        }
        val listed = UDropUploader(http, key1, key2).listAllFiles(onProgress).map { file ->
            ResolveHostFile(
                destination = UploadDestination.UDROP,
                id = file.fileId,
                code = file.code,
                name = file.name,
                sizeBytes = file.sizeBytes,
                url = file.url,
                folder = file.folderName,
            )
        }
        return classifyListedHost(
            destination = UploadDestination.UDROP,
            allItems = allItems,
            listed = listed,
        )
    }

    private suspend fun checkFilemoon(
        allItems: List<MediaItem>,
        onProgress: (String) -> Unit,
    ): ResolveHostResult {
        val apiKey = settings.filemoonApiKey?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            throw ImgVaultException("Filemoon API key is not configured. Add it in Settings → Filemoon.")
        }
        val listed = FilemoonUploader(http, apiKey).listAllFiles(onProgress).map { file ->
            ResolveHostFile(
                destination = UploadDestination.FILEMOON,
                id = file.filecode,
                code = file.filecode,
                name = file.name,
                sizeBytes = file.sizeBytes,
                url = "https://filemoon.sx/d/${file.filecode}",
            )
        }
        return classifyListedHost(
            destination = UploadDestination.FILEMOON,
            allItems = allItems,
            listed = listed,
        )
    }

    private suspend fun checkTelegram(
        allItems: List<MediaItem>,
        onProgress: (String) -> Unit,
    ): ResolveHostResult {
        val token = settings.telegramBotToken?.trim().orEmpty()
        val channel = settings.telegramChannel?.trim().orEmpty()
        if (token.isEmpty() || channel.isEmpty()) {
            throw ImgVaultException(
                "Telegram bot token / channel are not configured. Add them in Settings → Telegram.",
            )
        }
        val isPrivate = isNumericTelegramChannel(channel)
        val listedIds = if (isPrivate) {
            null
        } else {
            telegram.listChannelPostIds(channel, onProgress = onProgress)
        }
        val judged = allItems.filter { item ->
            isJudgedRow(item) &&
                collectHostRefs(item, UploadDestination.TELEGRAM, forJudging = true)
                    .hasPrimaryRef
        }
        onProgress("Verifying ${judged.size} Telegram copies…")
        val semaphore = Semaphore(6)
        val probes = coroutineScope {
            judged.map { item ->
                async {
                    semaphore.withPermit {
                        item.id to probeTelegramItem(item, token, channel, listedIds)
                    }
                }
            }.awaitAll().toMap()
        }
        return classifyTelegram(
            allItems = allItems,
            listedMessageIds = listedIds,
            probesByItemId = probes,
            orphanNote = if (isPrivate) {
                "This Telegram channel is private (numeric id), so its posts " +
                    "cannot be enumerated from Android — orphan posts are " +
                    "UNKNOWN, not zero. Stored copies are still verified by " +
                    "Bot API getFile where a file id exists; message-only " +
                    "copies stay unverified, never broken."
            } else {
                ""
            },
        )
    }

    /** one item's Telegram verdict: listing/post page first, getFile for file ids */
    private suspend fun probeTelegramItem(
        item: MediaItem,
        token: String,
        channel: String,
        listedIds: Set<Long>?,
    ): ResolveProbe {
        val refs = collectHostRefs(item, UploadDestination.TELEGRAM, forJudging = true)
        if (item.mediaKind == "scene") {
            return probeTelegramScene(item, refs, token, channel, listedIds)
        }
        val messageIds = refs.messageIds + refs.urls.mapNotNull { telegramMessageIdFromUrl(it) }
        if (messageIds.isNotEmpty() && listedIds != null) {
            val listed = messageIds.firstOrNull { it in listedIds }
            if (listed != null) {
                return ResolveProbe(
                    ResolveProbeStatus.FOUND,
                    "Post $listed is in the live channel listing",
                )
            }
            var unverifiedReason = ""
            for (messageId in messageIds) {
                when (val probe = telegram.probePostPage(channel, messageId)) {
                    TelegramPostProbe.Alive -> return ResolveProbe(
                        ResolveProbeStatus.FOUND,
                        "Post $messageId is live on its post page (listing lag)",
                    )
                    TelegramPostProbe.Gone -> Unit
                    is TelegramPostProbe.Unverified -> unverifiedReason = probe.reason
                }
            }
            return if (unverifiedReason.isNotEmpty()) {
                ResolveProbe(
                    ResolveProbeStatus.UNVERIFIED,
                    "Post absent from the listing and the post-page probe " +
                        "could not verify it: $unverifiedReason",
                )
            } else {
                ResolveProbe(
                    ResolveProbeStatus.BROKEN,
                    "Post ${messageIds.joinToString(", ")} is neither in the " +
                        "channel listing nor live on its post page",
                )
            }
        }
        val fileId = refs.fileIds.firstOrNull().orEmpty()
        if (fileId.isNotEmpty()) {
            return when (val probe = telegram.probeFileId(token, fileId)) {
                is TelegramFileProbe.Found -> ResolveProbe(
                    ResolveProbeStatus.FOUND,
                    "Bot API getFile verified the stored file id",
                )
                is TelegramFileProbe.Broken -> ResolveProbe(
                    ResolveProbeStatus.BROKEN, probe.reason,
                )
                is TelegramFileProbe.Unverified -> ResolveProbe(
                    ResolveProbeStatus.UNVERIFIED, probe.reason,
                )
            }
        }
        return ResolveProbe(
            ResolveProbeStatus.UNVERIFIED,
            if (messageIds.isNotEmpty()) {
                "Private channel and no file id stored — the post cannot " +
                    "be verified from Android, so it is not marked broken"
            } else {
                "Only a Telegram link is stored, with no message or file id " +
                    "to verify — not marked broken"
            },
        )
    }

    private suspend fun probeTelegramScene(
        item: MediaItem,
        refs: HostRefs,
        token: String,
        channel: String,
        listedIds: Set<Long>?,
    ): ResolveProbe {
        suspend fun partVerdict(keys: Set<String>, label: String): ResolveProbe? {
            if (keys.isEmpty()) return null
            val messageIds = keys.mapNotNull { it.toLongOrNull() }
            val fileIds = keys.filter { it.toLongOrNull() == null }
            if (messageIds.isNotEmpty() && listedIds != null) {
                if (messageIds.any { it in listedIds }) {
                    return ResolveProbe(
                        ResolveProbeStatus.FOUND, "$label post is in the channel listing",
                    )
                }
                var unverified = ""
                for (messageId in messageIds) {
                    when (val probe = telegram.probePostPage(channel, messageId)) {
                        TelegramPostProbe.Alive -> return ResolveProbe(
                            ResolveProbeStatus.FOUND,
                            "$label post is live on its post page (listing lag)",
                        )
                        TelegramPostProbe.Gone -> Unit
                        is TelegramPostProbe.Unverified -> unverified = probe.reason
                    }
                }
                if (fileIds.isEmpty()) {
                    return if (unverified.isNotEmpty()) {
                        ResolveProbe(
                            ResolveProbeStatus.UNVERIFIED,
                            "$label post absent from the listing; probe unverified: $unverified",
                        )
                    } else {
                        ResolveProbe(
                            ResolveProbeStatus.BROKEN,
                            "$label post is neither in the listing nor live on its post page",
                        )
                    }
                }
            }
            val fileId = fileIds.firstOrNull().orEmpty()
            if (fileId.isNotEmpty()) {
                return when (val probe = telegram.probeFileId(token, fileId)) {
                    is TelegramFileProbe.Found -> ResolveProbe(
                        ResolveProbeStatus.FOUND,
                        "$label verified by Bot API getFile",
                    )
                    is TelegramFileProbe.Broken -> ResolveProbe(
                        ResolveProbeStatus.BROKEN, "$label: ${probe.reason}",
                    )
                    is TelegramFileProbe.Unverified -> ResolveProbe(
                        ResolveProbeStatus.UNVERIFIED, "$label: ${probe.reason}",
                    )
                }
            }
            return ResolveProbe(
                ResolveProbeStatus.UNVERIFIED,
                "$label post cannot be verified from Android (private channel, " +
                    "no file id) — not marked broken",
            )
        }
        val spz = partVerdict(refs.sceneSpzKeys, "SPZ")
        val texture = partVerdict(refs.sceneTextureKeys, "Texture")
        val textureExpected = item.textureUrl.isNotEmpty() ||
            (item.textureFileSize ?: 0L) > 0L || refs.sceneTextureKeys.isNotEmpty()
        val verdicts = listOfNotNull(spz, texture)
        return when {
            verdicts.any { it.status == ResolveProbeStatus.BROKEN } -> ResolveProbe(
                ResolveProbeStatus.BROKEN,
                verdicts.filter { it.status == ResolveProbeStatus.BROKEN }
                    .joinToString("; ") { it.reason },
            )
            spz == null -> ResolveProbe(
                ResolveProbeStatus.BROKEN,
                "No Telegram SPZ copy stored for this scene",
            )
            textureExpected && texture == null -> ResolveProbe(
                ResolveProbeStatus.BROKEN,
                "No Telegram texture copy stored for this scene",
            )
            verdicts.any { it.status == ResolveProbeStatus.UNVERIFIED } -> ResolveProbe(
                ResolveProbeStatus.UNVERIFIED,
                verdicts.joinToString("; ") { it.reason },
            )
            else -> ResolveProbe(
                ResolveProbeStatus.FOUND,
                verdicts.joinToString("; ") { it.reason },
            )
        }
    }

    private suspend fun checkProbedImageHost(
        destination: UploadDestination,
        allItems: List<MediaItem>,
        onProgress: (String) -> Unit,
    ): ResolveHostResult {
        val label = hostLabel(destination.hostKey)
        val judged = allItems.filter { item ->
            isJudgedRow(item) &&
                collectHostRefs(item, destination, forJudging = true).hasPrimaryRef
        }
        onProgress("Checking ${judged.size} stored $label URLs live…")
        val semaphore = Semaphore(8)
        val probes = coroutineScope {
            judged.map { item ->
                async {
                    semaphore.withPermit {
                        val refs = collectHostRefs(item, destination, forJudging = true)
                        val url = refs.urls.firstOrNull { it.startsWith("http") }.orEmpty()
                        item.id to probeImageUrl(destination, url)
                    }
                }
            }.awaitAll().toMap()
        }
        return classifyProbedImageHost(destination, allItems, probes)
    }

    /** HEAD first, one-byte GET when HEAD is refused; 404/410 is broken, refusal is unverified */
    private suspend fun probeImageUrl(
        destination: UploadDestination,
        url: String,
    ): ResolveProbe = withContext(Dispatchers.IO) {
        val label = hostLabel(destination.hostKey)
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return@withContext ResolveProbe(
                ResolveProbeStatus.BROKEN,
                "Stored $label reference is not an http(s) URL: $url",
            )
        }
        try {
            val head = Request.Builder().url(url).head().build()
            val headResult = http.newCall(head).execute().use { resp ->
                resp.code to resp.header("Content-Type").orEmpty()
            }
            if (headResult.first == 405 || headResult.first == 501) {
                val get = Request.Builder().url(url)
                    .header("Range", "bytes=0-0").get().build()
                val getResult = http.newCall(get).execute().use { resp ->
                    resp.code to resp.header("Content-Type").orEmpty()
                }
                classifyImageProbe(destination, getResult.first, getResult.second)
            } else {
                classifyImageProbe(destination, headResult.first, headResult.second)
            }
        } catch (error: Exception) {
            ResolveProbe(
                ResolveProbeStatus.UNVERIFIED,
                "Stored $label URL could not be reached " +
                    "(${error.message ?: error::class.java.simpleName}) — not marked broken",
            )
        }
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    /** re-upload a missing/broken leg through the missing-host machinery */
    suspend fun reupload(
        context: Context,
        item: MediaItem,
        destination: UploadDestination,
        replaceExisting: Boolean,
        onProgress: (String) -> Unit,
    ): MediaItem = MissingHostRetryRunner.retry(
        context = context,
        item = item,
        destination = destination,
        onProgress = onProgress,
        replaceExisting = replaceExisting,
    )

    /** remove a dead DB reference; the host file itself is not touched */
    suspend fun removeDeadReference(
        itemId: String,
        destination: UploadDestination,
    ): MediaItem = gallery.removeHostCopy(itemId, destination)

    suspend fun setUnsupportedDismissed(
        itemId: String,
        destination: UploadDestination,
        dismissed: Boolean,
    ): MediaItem = gallery.setHostUnsupportedDismissed(itemId, destination, dismissed)

    /**
     * Link one orphan file to one item. The candidate is re-read
     * fresh; a pending-upload reservation clears its pending flags
     * in the same write. Telegram orphans know only a message id —
     * the stored copy says so honestly (post page + message id, no
     * file id, so read-back stays unavailable until a re-upload).
     */
    suspend fun linkOrphan(
        file: ResolveHostFile,
        candidateId: String,
    ): MediaItem {
        val candidate = gallery.loadRowAny(candidateId)
            ?: throw ImgVaultException("That item is not in the library any more.")
        if (candidate.deletedAt.isNotEmpty()) {
            throw ImgVaultException("That item is in trash — restore it before linking a host file.")
        }
        if (candidate.isVaulted) {
            throw ImgVaultException("Vaulted items keep no plaintext host copies.")
        }
        val copy = buildOrphanCopy(file, candidate)
        return gallery.updateHostCopy(
            candidateId,
            copy,
            clearPendingUpload = isPendingUploadItem(candidate),
        )
    }

    /**
     * Add one orphan to the gallery as its own new item (1.0.103):
     * the healing path for a host file no row references — the
     * upload landed, the gallery row never did (or holds different
     * content). The reference set is re-proven from fresh rows
     * first, exactly like the orphan delete: if a row now
     * references the file this refuses naming that row instead of
     * duplicating it. The row is planned from the listing metadata
     * ([orphanGalleryPlan]: deterministic host+file id, title from
     * filename, kind/mime from extension, listed size) and lands
     * through the same verified insert as an upload, so success
     * means a visible row carrying this host copy. The host file
     * itself is never moved or deleted.
     */
    suspend fun addOrphanToGallery(file: ResolveHostFile): MediaItem {
        requireOrphanUnreferenced(file, "Not added")
        val plan = orphanGalleryPlan(file)
        val copy = buildOrphanCopy(
            file,
            MediaItem(
                id = plan.id,
                kind = plan.kind,
                isVideo = plan.isVideo,
                fileName = plan.fileName,
            ),
        )
        val texture = file.textureFiles.firstOrNull()
        val result = gallery.insertUploadedItem(
            id = plan.id,
            title = plan.title,
            fileName = plan.fileName,
            mimeType = plan.mimeType,
            sizeBytes = plan.sizeBytes,
            isVideo = plan.isVideo,
            kind = if (plan.kind == "audio" || plan.kind == "scene") plan.kind else "",
            thumbUrl = file.thumbUrl,
            spzUrl = copy.sceneSpzUrl,
            spzFileSize = if (plan.kind == "scene") {
                plan.sizeBytes.takeIf { it > 0L }
            } else {
                null
            },
            textureUrl = copy.sceneTextureUrl,
            textureFileSize = texture?.sizeBytes?.takeIf { it > 0L },
            hostCopies = listOf(copy),
        )
        return gallery.loadRowAny(result.id)
            ?: throw ImgVaultException(
                "The orphan was added as gallery row ${result.id}, but the " +
                    "row could not be re-read — re-run the check.",
            )
    }

    /**
     * Land one listed host file as a gallery row under caller
     * metadata (1.0.104 DONE-queue heal): the queue row's title /
     * filename / mime / size / source link / collection / tags,
     * under the deterministic heal id, through the same verified
     * insert as an upload. [requireUnreferenced] is the orphan
     * gate; the sweep turns it off only for the exact file a
     * trashed-before-DONE row references (the upload overwrote /
     * renamed onto that path after the trash — the trashed row
     * stays untouched, the healed row is a second visible row
     * carrying the uploaded copy). The host file is never moved
     * or deleted.
     */
    suspend fun addHostFileToGallery(
        file: ResolveHostFile,
        id: String,
        title: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        sourcePageUrl: String = "",
        collectionId: String? = null,
        tags: List<String> = emptyList(),
        requireUnreferenced: Boolean = true,
    ): MediaItem {
        if (requireUnreferenced) requireOrphanUnreferenced(file, "Not healed")
        val plan = orphanGalleryPlan(file)
        val copy = buildOrphanCopy(
            file,
            MediaItem(
                id = id,
                kind = plan.kind,
                isVideo = plan.isVideo,
                fileName = fileName,
            ),
        )
        val texture = file.textureFiles.firstOrNull()
        val result = gallery.insertUploadedItem(
            id = id,
            title = title.ifBlank { plan.title },
            fileName = fileName.ifBlank { plan.fileName },
            mimeType = mimeType.ifBlank { plan.mimeType },
            sizeBytes = sizeBytes.takeIf { it > 0L } ?: plan.sizeBytes,
            isVideo = plan.isVideo,
            kind = if (plan.kind == "audio" || plan.kind == "scene") plan.kind else "",
            thumbUrl = file.thumbUrl,
            sourcePageUrl = sourcePageUrl,
            collectionId = collectionId,
            tags = tags,
            spzUrl = copy.sceneSpzUrl,
            spzFileSize = if (plan.kind == "scene") {
                (sizeBytes.takeIf { it > 0L } ?: plan.sizeBytes).takeIf { it > 0L }
            } else {
                null
            },
            textureUrl = copy.sceneTextureUrl,
            textureFileSize = texture?.sizeBytes?.takeIf { it > 0L },
            hostCopies = listOf(copy),
        )
        return gallery.loadRowAny(result.id)
            ?: throw ImgVaultException(
                "The healed gallery row ${result.id} could not be " +
                    "re-read — re-run the check.",
            )
    }

    private suspend fun buildOrphanCopy(
        file: ResolveHostFile,
        candidate: MediaItem,
    ): UploadedHostCopy {
        val destination = file.destination
        return when (destination) {
            UploadDestination.TERABOX -> {
                val dlink = mintTeraBoxDlink(file)
                val texture = file.textureFiles.firstOrNull()
                val textureDlink = texture?.let { mintTeraBoxDlink(it) }.orEmpty()
                UploadedHostCopy(
                    destination = destination,
                    watchUrl = "https://www.terabox.com/sharing/link?fidlist=[${file.id}]",
                    directUrl = dlink,
                    thumbUrl = file.thumbUrl,
                    fileId = file.id,
                    teraboxPath = file.path,
                    teraboxFsId = file.id,
                    sceneSpzUrl = if (candidate.mediaKind == "scene") dlink else "",
                    sceneTextureUrl = textureDlink,
                    sceneSpzFileId = if (candidate.mediaKind == "scene") file.id else "",
                    sceneTextureFileId = texture?.id.orEmpty(),
                )
            }
            UploadDestination.UDROP -> {
                val key1 = settings.udropKey1?.trim().orEmpty()
                val key2 = settings.udropKey2?.trim().orEmpty()
                if (key1.isEmpty() || key2.isEmpty()) {
                    throw ImgVaultException("uDrop API keys are not configured. Add them in Settings → uDrop.")
                }
                val uploader = UDropUploader(http, key1, key2)
                val isScene = candidate.mediaKind == "scene"
                val spzUrl = if (isScene) uploader.downloadUrlFor(file.id) else ""
                val texture = file.textureFiles.firstOrNull()
                val textureUrl = texture?.let { uploader.downloadUrlFor(it.id) }.orEmpty()
                val watch = file.url.ifBlank { "https://www.udrop.com/file/${file.code}" }
                UploadedHostCopy(
                    destination = destination,
                    watchUrl = watch,
                    directUrl = buildUdropDirectUrl(file.id, file.name, file.url, watch)
                        .ifBlank { watch },
                    fileId = file.id,
                    sceneSpzUrl = spzUrl,
                    sceneTextureUrl = textureUrl,
                    sceneSpzFileId = if (isScene) file.id else "",
                    sceneTextureFileId = texture?.id.orEmpty(),
                )
            }
            UploadDestination.FILEMOON -> UploadedHostCopy(
                destination = destination,
                watchUrl = "https://filemoon.sx/d/${file.id}",
                directUrl = "https://filemoon.sx/e/${file.id}",
                fileId = file.id,
            )
            UploadDestination.TELEGRAM -> {
                val channel = settings.telegramChannel?.trim().orEmpty()
                val postUrl = telegramPostPageUrl(channel, file.messageId)
                val isScene = candidate.mediaKind == "scene"
                UploadedHostCopy(
                    destination = destination,
                    watchUrl = postUrl,
                    directUrl = postUrl,
                    messageId = file.messageId,
                    sceneSpzUrl = if (isScene) postUrl else "",
                    sceneSpzMessageId = if (isScene) file.messageId else 0L,
                )
            }
            // unlistable today, so no orphan reaches here; the copy
            // shape is still the listing's url/id, ready if a
            // listing ever exists — never a guessed link
            UploadDestination.IMGBB, UploadDestination.PIXVID -> UploadedHostCopy(
                destination = destination,
                url = file.url,
                directUrl = file.url,
                thumbUrl = file.thumbUrl,
                fileId = file.id.ifEmpty { file.code },
            )
        }
    }

    private suspend fun mintTeraBoxDlink(file: ResolveHostFile): String {
        return when (
            val outcome = teraBoxClient.resolveDlinkDetailed(
                fsId = file.id,
                fileName = file.name,
                knownPath = file.path,
            )
        ) {
            is TeraBoxMintOutcome.Success -> outcome.url
            is TeraBoxMintOutcome.Failed -> throw ImgVaultException(
                "The TeraBox orphan could not be added or linked: ${outcome.message}",
            )
        }
    }

    /**
     * Re-prove from fresh rows that no gallery, vault, trash or
     * scene row references this orphan — the fail-closed gate both
     * the orphan delete and Add to gallery run before acting, so a
     * stale check never deletes a live file or duplicates a row
     * that landed meanwhile. [refusal] names the refused action.
     */
    private suspend fun requireOrphanUnreferenced(
        file: ResolveHostFile,
        refusal: String,
    ) {
        val fresh = gallery.loadResolveRows()
        val claimKeys = file.claimKeys() +
            file.textureFiles.flatMap { it.claimKeys() }
        for (item in fresh) {
            if (item.id.startsWith("__imgvault_")) continue
            val refs = collectHostRefs(item, file.destination, forJudging = false)
            val referenced = if (file.destination == UploadDestination.TERABOX) {
                val index = TeraBoxRefIndex()
                for (id in refs.ids) index.add(id, "")
                for (name in refs.names) {
                    if (refs.ids.isEmpty()) index.add("", name)
                    else for (id in refs.ids) index.add(id, name)
                }
                index.isReferenced(file.id, file.name) ||
                    file.textureFiles.any { index.isReferenced(it.id, it.name) }
            } else {
                refs.allClaimKeys().any { it in claimKeys }
            }
            if (referenced) {
                throw ImgVaultException(
                    "$refusal: \"${item.title.ifBlank { item.fileName }.ifBlank { item.id }}\" " +
                        "now references this ${hostLabel(file.hostKey)} file. Re-run the check.",
                )
            }
        }
    }

    /**
     * Delete one orphan, fail-closed: fresh rows first, and if any
     * row now references the file the delete refuses naming that
     * row. Group deletes (scene + textures) report partial success
     * exactly — never a silent half-delete claimed complete.
     */
    suspend fun deleteOrphan(file: ResolveHostFile) {
        requireOrphanUnreferenced(file, "Not deleted")
        when (file.destination) {
            UploadDestination.UDROP -> deleteUdropOrphan(file)
            UploadDestination.FILEMOON -> {
                val apiKey = settings.filemoonApiKey?.trim().orEmpty()
                if (apiKey.isEmpty()) {
                    throw ImgVaultException("Filemoon API key is not configured. Add it in Settings → Filemoon.")
                }
                FilemoonUploader(http, apiKey).deleteFile(file.id)
            }
            UploadDestination.TERABOX -> deleteTeraBoxOrphan(file)
            UploadDestination.TELEGRAM -> deleteTelegramOrphan(file)
            UploadDestination.IMGBB, UploadDestination.PIXVID -> throw ImgVaultException(
                "${hostLabel(file.hostKey)} orphans cannot be listed, " +
                    "so there is no orphan file to delete.",
            )
        }
    }

    private suspend fun deleteUdropOrphan(file: ResolveHostFile) {
        val key1 = settings.udropKey1?.trim().orEmpty()
        val key2 = settings.udropKey2?.trim().orEmpty()
        if (key1.isEmpty() || key2.isEmpty()) {
            throw ImgVaultException("uDrop API keys are not configured. Add them in Settings → uDrop.")
        }
        val uploader = UDropUploader(http, key1, key2)
        val targets = file.textureFiles + file
        val failures = mutableListOf<String>()
        var deleted = 0
        for (target in targets) {
            try {
                uploader.deleteFile(target.id)
                deleted++
            } catch (error: Exception) {
                failures += "${target.displayName}: ${error.message ?: error::class.java.simpleName}"
            }
        }
        if (failures.isNotEmpty()) {
            throw ImgVaultException(
                "uDrop orphan delete partially failed ($deleted of ${targets.size} deleted): " +
                    failures.joinToString("; "),
            )
        }
    }

    private suspend fun deleteTeraBoxOrphan(file: ResolveHostFile) {
        val targets = file.textureFiles + file
        val failures = mutableListOf<String>()
        var deleted = 0
        for (target in targets) {
            val path = target.path
            if (!path.startsWith("/") || path == "/" || !isTeraBoxRootFile(target)) {
                failures += "${target.displayName}: refusing to delete " +
                    "non-root or non-absolute path \"$path\""
                continue
            }
            when (val outcome = teraBoxClient.deleteFile(path)) {
                TeraBoxDeleteOutcome.Deleted, TeraBoxDeleteOutcome.AlreadyGone -> deleted++
                is TeraBoxDeleteOutcome.Failed ->
                    failures += "${target.displayName}: ${outcome.detail}"
            }
        }
        if (failures.isNotEmpty()) {
            throw ImgVaultException(
                "TeraBox orphan delete partially failed ($deleted of ${targets.size} " +
                    "moved to the recycle bin): " + failures.joinToString("; "),
            )
        }
    }

    private suspend fun deleteTelegramOrphan(file: ResolveHostFile) {
        val token = settings.telegramBotToken?.trim().orEmpty()
        val channel = settings.telegramChannel?.trim().orEmpty()
        if (token.isEmpty() || channel.isEmpty()) {
            throw ImgVaultException(
                "Telegram bot token / channel are not configured. Add them in Settings → Telegram.",
            )
        }
        when (val outcome = telegram.deleteMessage(token, channel, file.messageId)) {
            TelegramDeleteOutcome.Deleted, TelegramDeleteOutcome.AlreadyGone -> Unit
            TelegramDeleteOutcome.CantDelete48h -> throw ImgVaultException(
                "Telegram post ${file.messageId} is older than the bot's 48h " +
                    "delete window and still exists — delete the post in the " +
                    "channel, then re-run the check.",
            )
            is TelegramDeleteOutcome.Failed -> throw ImgVaultException(
                "Telegram orphan delete failed for post ${file.messageId}: ${outcome.detail}",
            )
        }
    }
}

/** message id out of a stored t.me post URL, or null */
internal fun telegramMessageIdFromUrl(url: String): Long? {
    val match = Regex("""t\.me/(?:c/\d+/|[A-Za-z0-9_]+/)(\d+)""").find(url)
    return match?.groupValues?.getOrNull(1)?.toLongOrNull()
}

/**
 * Pure image-URL probe verdict: 2xx/206 found (an HTML answer is
 * unverified — a challenge page is not proof of death), 404/410
 * broken, everything else unverified with the status named.
 */
internal fun classifyImageProbe(
    destination: UploadDestination,
    statusCode: Int,
    contentType: String,
): ResolveProbe {
    val label = hostLabel(destination.hostKey)
    return when {
        statusCode in 200..299 && contentType.contains("text/html", ignoreCase = true) ->
            ResolveProbe(
                ResolveProbeStatus.UNVERIFIED,
                "$label served an HTML page for the stored image URL " +
                    "(HTTP $statusCode) — not marked broken",
            )
        statusCode in 200..299 -> ResolveProbe(
            ResolveProbeStatus.FOUND,
            "Stored $label URL answered HTTP $statusCode live",
        )
        statusCode == 404 || statusCode == 410 -> ResolveProbe(
            ResolveProbeStatus.BROKEN,
            "Stored $label URL answered HTTP $statusCode — the copy is gone",
        )
        else -> ResolveProbe(
            ResolveProbeStatus.UNVERIFIED,
            "Stored $label URL answered HTTP $statusCode — not marked broken",
        )
    }
}
