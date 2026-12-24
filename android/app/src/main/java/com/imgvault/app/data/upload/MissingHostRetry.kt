package com.imgvault.app.data.upload

import android.content.Context
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.coroutines.runCatchingCancellable
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.resolve.withoutHostCopy
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.scene.SceneFetchPlan
import com.imgvault.app.data.scene.SceneFileStore
import com.imgvault.app.data.scene.sceneFetchPlan
import com.imgvault.app.data.scene.sceneHostKey
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Request

/**
 * Missing-host retry (parity #14): a detail Host copies row that is
 * Missing but capable gets a Retry that uploads that one leg from a
 * surviving copy/source, through the same [uploadHostCopy] /
 * [uploadSceneHostCopy] legs the queue worker runs, and records it
 * on the existing Neon row in place.
 *
 * Eligibility is pure ([missingHostRetryPlan]) so the detail row can
 * say WHY a retry is impossible — unsupported kind, missing key,
 * over the host cap, no surviving source — instead of showing a
 * button that can only fail. The runner re-checks the plan, then
 * acquires source bytes with validation (an HTML watch page is
 * never uploaded as media), uploads, and merges the copy back.
 */

/** which host credentials are present — booleans only, never values */
data class MissingHostRetryConfig(
    val terabox: Boolean = false,
    val telegram: Boolean = false,
    val imgbb: Boolean = false,
    val pixvid: Boolean = false,
    val filemoon: Boolean = false,
    val udrop: Boolean = false,
)

/** how the surviving source bytes are acquired */
enum class MissingHostSourceKind {
    TERABOX_MINT,
    TELEGRAM_FILE,
    UDROP_SIGNED,
    DIRECT_URL,
    SOURCE_IMAGE,
    SCENE_BUNDLE,
}

/**
 * The retry verdict for one missing host. [reason] empty = eligible;
 * otherwise it is the exact line the detail row shows.
 */
data class MissingHostRetryPlan(
    val destination: UploadDestination,
    val sourceKind: MissingHostSourceKind? = null,
    val sourceHostKey: String = "",
    val sourceUrl: String = "",
    val sourceFileId: String = "",
    val reason: String = "",
) {
    val eligible: Boolean get() = reason.isEmpty() && sourceKind != null
    val sourceLabel: String get() = hostLabel(sourceHostKey)
}

private fun uploadKindForItem(item: MediaItem): UploadKind = when (item.mediaKind) {
    "video" -> UploadKind.VIDEO
    "audio" -> UploadKind.AUDIO
    "scene" -> UploadKind.SCENE
    "image" -> UploadKind.IMAGE
    else -> UploadKind.OTHER
}

/** scene host keys that already hold a copy, from sceneFiles + the spz link shape */
fun storedSceneHostKeys(item: MediaItem): Set<String> {
    val keys = linkedSetOf<String>()
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    for ((key, value) in sceneFiles) {
        if (key == "host") continue
        val parts = value.asJsonObjectOrEmpty()
        val spz = parts["spz"].asJsonObjectOrEmpty()
        if (spz.isNotEmpty() || parts.isNotEmpty()) keys += key.lowercase()
    }
    val primary = sceneHostKey(item)
    if (primary.isNotEmpty() && (item.spzUrl.isNotEmpty() ||
            item.extra["sceneSpzFileId"].asTextOrEmpty().isNotEmpty())
    ) {
        keys += primary
    }
    return keys
}

/** true when this host already holds a copy of the item */
fun hostCopyStored(item: MediaItem, destination: UploadDestination): Boolean {
    val key = destination.hostKey
    if (item.mediaKind == "scene") return key in storedSceneHostKeys(item)
    val link = item.imageHosts[key] ?: item.videoHosts[key]
    return link?.hasAnything == true
}

private fun missingConfigReason(
    destination: UploadDestination,
    config: MissingHostRetryConfig,
): String? = when (destination) {
    UploadDestination.TERABOX ->
        if (config.terabox) null else "No TeraBox session in Settings — log in first"
    UploadDestination.TELEGRAM ->
        if (config.telegram) null else "No Telegram bot token / channel in Settings"
    UploadDestination.IMGBB ->
        if (config.imgbb) null else "No ImgBB API key in Settings"
    UploadDestination.PIXVID ->
        if (config.pixvid) null else "No Pixvid API key in Settings"
    UploadDestination.FILEMOON ->
        if (config.filemoon) null else "No Filemoon API key in Settings"
    UploadDestination.UDROP ->
        if (config.udrop) null else "No uDrop keys in Settings"
}

/** does the item carry a texture part that a scene retry must not drop? */
fun sceneTextureExpected(item: MediaItem): Boolean {
    if (item.textureUrl.isNotEmpty() || (item.textureFileSize ?: 0L) > 0L) return true
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    return sceneFiles.values.any { value ->
        value.asJsonObjectOrEmpty()["texture"].asJsonObjectOrEmpty().isNotEmpty()
    } || item.extra["sceneTextureFileId"].asTextOrEmpty().isNotEmpty()
}

/** a recoverable texture handle exists (host file id or a direct link) */
fun sceneTextureRecoverable(item: MediaItem): Boolean {
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    val byId = sceneFiles.values.any { value ->
        value.asJsonObjectOrEmpty()["texture"].asJsonObjectOrEmpty()["fileId"]
            .asTextOrEmpty().isNotEmpty()
    }
    if (byId) return true
    if (item.extra["sceneTextureFileId"].asTextOrEmpty().isNotEmpty()) return true
    val url = item.textureUrl.trim()
    return url.startsWith("http") && !isTelegramPostPageUrl(url)
}

private fun capReason(item: MediaItem, destination: UploadDestination): String? {
    if (item.mediaKind == "scene") {
        if (destination == UploadDestination.TELEGRAM) {
            val biggest = maxOf(item.spzFileSize ?: 0L, item.textureFileSize ?: 0L)
            if (biggest > TELEGRAM_GETFILE_MAX_BYTES) {
                return "Telegram cannot take this scene: " +
                    "${formatBytesForError(biggest)} is over its " +
                    "${formatBytesForError(TELEGRAM_GETFILE_MAX_BYTES)} document limit."
            }
        }
        return null
    }
    val size = item.fileSize ?: return null
    val mime = item.fileType.takeIf { it.contains('/') }.orEmpty()
    val rejection = partitionHostsByUploadLimit(
        listOf(destination), size, item.fileName, mime,
    ).rejected.firstOrNull()
    return rejection?.reason
}

private fun scenePlan(
    item: MediaItem,
    destination: UploadDestination,
): MissingHostRetryPlan {
    val fetch = sceneFetchPlan(item)
    if (fetch is SceneFetchPlan.Missing) {
        return MissingHostRetryPlan(
            destination,
            reason = "No surviving scene source: ${fetch.reason}",
        )
    }
    if (sceneTextureExpected(item) && !sceneTextureRecoverable(item)) {
        return MissingHostRetryPlan(
            destination,
            reason = "The scene texture cannot be recovered from the stored " +
                "links — refusing to upload a degraded scene without it.",
        )
    }
    return MissingHostRetryPlan(
        destination = destination,
        sourceKind = MissingHostSourceKind.SCENE_BUNDLE,
        sourceHostKey = sceneHostKey(item).ifEmpty { "scene" },
    )
}

private fun regularSourcePlan(
    item: MediaItem,
    destination: UploadDestination,
    config: MissingHostRetryConfig,
): MissingHostRetryPlan {
    // 1. TeraBox: mint a fresh dlink from the stored path / fs_id —
    //    the stored dlink is 8h-stale and never trusted as bytes.
    if ((item.teraboxPath.isNotEmpty() || item.teraboxFsId.isNotEmpty()) &&
        destination != UploadDestination.TERABOX
    ) {
        if (!config.terabox) {
            // fall through: another copy may still serve
        } else {
            return MissingHostRetryPlan(
                destination = destination,
                sourceKind = MissingHostSourceKind.TERABOX_MINT,
                sourceHostKey = "terabox",
                sourceFileId = item.teraboxFsId,
            )
        }
    }
    // 2. Telegram: getFile read-back, only inside the Bot API cap.
    val telegram = item.imageHosts["telegram"] ?: item.videoHosts["telegram"]
    val telegramFileId = telegram?.fileId.orEmpty()
        .ifEmpty { item.extra["telegramFileId"].asTextOrEmpty() }
    if (telegramFileId.isNotEmpty() && destination != UploadDestination.TELEGRAM &&
        config.telegram &&
        (item.fileSize == null || item.fileSize <= TELEGRAM_GETFILE_MAX_BYTES)
    ) {
        return MissingHostRetryPlan(
            destination = destination,
            sourceKind = MissingHostSourceKind.TELEGRAM_FILE,
            sourceHostKey = "telegram",
            sourceFileId = telegramFileId,
        )
    }
    // 3. uDrop: signed download URL from the stored file id.
    val udrop = item.videoHosts["udrop"]
    val udropFileId = udrop?.fileId.orEmpty()
        .ifEmpty { item.extra["udropFileId"].asTextOrEmpty() }
    if (udropFileId.isNotEmpty() && destination != UploadDestination.UDROP &&
        config.udrop
    ) {
        return MissingHostRetryPlan(
            destination = destination,
            sourceKind = MissingHostSourceKind.UDROP_SIGNED,
            sourceHostKey = "udrop",
            sourceFileId = udropFileId,
        )
    }
    // 4. A direct file link on a surviving host (never a watch page,
    //    never a t.me post page, never a thumbnail).
    val links = (item.imageHosts + item.videoHosts)
    for ((key, link) in links) {
        if (key == destination.hostKey) continue
        val url = listOf(link.directUrl, link.displayUrl, link.url)
            .firstOrNull { candidate ->
                candidate.startsWith("http") && !isTelegramPostPageUrl(candidate) &&
                    !isWatchPageUrl(key, candidate, link)
            }.orEmpty()
        if (url.isNotEmpty()) {
            return MissingHostRetryPlan(
                destination = destination,
                sourceKind = MissingHostSourceKind.DIRECT_URL,
                sourceHostKey = key,
                sourceUrl = url,
            )
        }
    }
    // 5. The original source image (images only).
    if (item.mediaKind == "image" && item.sourceImageUrl.startsWith("http")) {
        return MissingHostRetryPlan(
            destination = destination,
            sourceKind = MissingHostSourceKind.SOURCE_IMAGE,
            sourceHostKey = "source",
            sourceUrl = item.sourceImageUrl,
        )
    }
    return MissingHostRetryPlan(
        destination,
        reason = "No surviving copy or source to upload from — " +
            "every stored link is a watch page or needs credentials " +
            "that are not configured.",
    )
}

/** a stored url that is the host's watch page, not the file itself */
private fun isWatchPageUrl(
    hostKey: String,
    candidate: String,
    link: com.imgvault.app.data.model.HostLink,
): Boolean {
    if (candidate == link.directUrl && candidate.isNotEmpty()) return false
    val lower = candidate.lowercase()
    return when (hostKey) {
        "filemoon" -> "/d/" in lower || "/e/" in lower
        "udrop" -> "/file/" in lower && link.directUrl.isEmpty() &&
            candidate == link.url
        "terabox" -> "terabox.com/main" in lower
        else -> false
    }
}

/**
 * The eligibility verdict for retrying [destination] on [item].
 * Order: row state, kind, already-stored, credentials, cap, source.
 */
fun missingHostRetryPlan(
    item: MediaItem,
    destination: UploadDestination,
    config: MissingHostRetryConfig,
): MissingHostRetryPlan {
    fun refused(reason: String) = MissingHostRetryPlan(destination, reason = reason)
    if (item.deletedAt.isNotEmpty()) {
        return refused("This item is in the trash — restore it before adding host copies.")
    }
    if (item.isVaulted) {
        return refused("Vaulted items keep no plaintext host copies — move it out first.")
    }
    if (item.mediaKind == "link") {
        return refused("Link items have no host copies.")
    }
    unsupportedKindReason(destination, uploadKindForItem(item))?.let {
        return refused(it)
    }
    if (hostCopyStored(item, destination)) {
        return refused("Already stored on ${hostLabel(destination.hostKey)}.")
    }
    missingConfigReason(destination, config)?.let { return refused(it) }
    capReason(item, destination)?.let { return refused(it) }
    return if (item.mediaKind == "scene") {
        scenePlan(item, destination)
    } else {
        regularSourcePlan(item, destination, config)
    }
}

/**
 * The eligibility verdict for RE-uploading a broken copy (parity
 * #15 Resolve): the same plan, judged on the item with the dead
 * destination blanked ([withoutHostCopy]) so the already-stored
 * refusal does not fire and the dead copy is never its own source.
 */
fun brokenHostRetryPlan(
    item: MediaItem,
    destination: UploadDestination,
    config: MissingHostRetryConfig,
): MissingHostRetryPlan = missingHostRetryPlan(
    withoutHostCopy(item, destination), destination, config,
)

/** the config snapshot the detail screen judges rows with */
fun missingHostRetryConfigFromSettings(): MissingHostRetryConfig {
    val settings = ServiceLocator.settings
    return MissingHostRetryConfig(
        terabox = !settings.teraboxCookie.isNullOrBlank(),
        telegram = !settings.telegramBotToken.isNullOrBlank() &&
            !settings.telegramChannel.isNullOrBlank(),
        imgbb = !settings.imgbbApiKey.isNullOrBlank(),
        pixvid = !settings.pixvidApiKey.isNullOrBlank(),
        filemoon = !settings.filemoonApiKey.isNullOrBlank(),
        udrop = !settings.udropKey1.isNullOrBlank() &&
            !settings.udropKey2.isNullOrBlank(),
    )
}

/**
 * Runs one missing-host retry end to end. [onProgress] names each
 * step with byte counts where they exist; every failure throws
 * [ImgVaultException] naming the host and the exact reason.
 */
object MissingHostRetryRunner {

    suspend fun retry(
        context: Context,
        item: MediaItem,
        destination: UploadDestination,
        /**
         * Resolve broken-copy re-upload: plan + source acquisition
         * run on the item with the dead destination blanked; the
         * landed copy overwrites the dead reference in place.
         * Sits before [onProgress] so trailing-lambda callers bind.
         */
        replaceExisting: Boolean = false,
        onProgress: (String) -> Unit,
    ): MediaItem {
        val effectiveItem = if (replaceExisting) {
            withoutHostCopy(item, destination)
        } else {
            item
        }
        val plan = missingHostRetryPlan(
            effectiveItem, destination, missingHostRetryConfigFromSettings(),
        )
        if (!plan.eligible) throw ImgVaultException(plan.reason)
        val label = hostLabel(destination.hostKey)
        val tempDir = File(
            ServiceLocator.cacheDir,
            "missing-host-retry/${item.id}-${destination.hostKey}-${System.currentTimeMillis()}",
        ).apply { mkdirs() }
        try {
            val copy = if (effectiveItem.mediaKind == "scene") {
                retryScene(context, effectiveItem, destination, tempDir, onProgress)
            } else {
                retryRegular(context, effectiveItem, destination, plan, tempDir, onProgress)
            }
            onProgress("Recording the $label copy…")
            val updated = ServiceLocator.galleryRepository.updateHostCopy(item.id, copy)
            onProgress("Stored on $label")
            return updated
        } catch (error: CancellationException) {
            throw error
        } catch (error: ImgVaultException) {
            throw error
        } catch (error: Exception) {
            throw ImgVaultException(
                "The $label retry failed: ${error.message ?: error::class.java.simpleName}",
                error,
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private suspend fun retryRegular(
        context: Context,
        item: MediaItem,
        destination: UploadDestination,
        plan: MissingHostRetryPlan,
        tempDir: File,
        onProgress: (String) -> Unit,
    ): UploadedHostCopy {
        val label = hostLabel(destination.hostKey)
        onProgress("Downloading the surviving copy from ${plan.sourceLabel}…")
        val url = when (plan.sourceKind) {
            MissingHostSourceKind.TERABOX_MINT -> mintTeraBox(context, item)
            MissingHostSourceKind.TELEGRAM_FILE ->
                telegramFileUrl(plan.sourceFileId, item.fileSize)
            MissingHostSourceKind.UDROP_SIGNED -> {
                val settings = ServiceLocator.settings
                UDropUploader(
                    ServiceLocator.http,
                    settings.udropKey1.orEmpty(),
                    settings.udropKey2.orEmpty(),
                ).downloadUrlFor(plan.sourceFileId)
            }
            MissingHostSourceKind.DIRECT_URL,
            MissingHostSourceKind.SOURCE_IMAGE,
            -> plan.sourceUrl
            else -> throw ImgVaultException("No source plan for the $label retry.")
        }
        val fileName = retryFileName(item, url)
        val file = File(tempDir, fileName)
        downloadValidated(url, plan.sourceLabel, file, expectedBytes = null) { read, total ->
            onProgress(
                "Downloading from ${plan.sourceLabel}… " +
                    "${formatBytesForError(read)}" +
                    if (total > 0) " of ${formatBytesForError(total)}" else "",
            )
        }
        val mime = item.fileType.takeIf { it.contains('/') }
            ?: mimeForExtractedFile(fileName)
        // the real bytes decide the cap, not the stored size alone
        checkHostUploadLimit(destination, file.length(), fileName, mime)
        onProgress("Uploading to $label…")
        return uploadHostCopy(
            destination = destination,
            file = file,
            fileName = fileName,
            mimeType = mime,
            title = item.title.ifBlank { fileName },
            settings = ServiceLocator.settings,
            http = ServiceLocator.http,
            teraBoxUploader = ServiceLocator.teraBoxUploader,
            onProgress = { uploaded, total ->
                onProgress(
                    "Uploading to $label… ${formatBytesForError(uploaded)}" +
                        if (total > 0) " of ${formatBytesForError(total)}" else "",
                )
            },
            onPhase = { phase -> onProgress(phase) },
        )
    }

    private suspend fun retryScene(
        context: Context,
        item: MediaItem,
        destination: UploadDestination,
        tempDir: File,
        onProgress: (String) -> Unit,
    ): UploadedHostCopy {
        val label = hostLabel(destination.hostKey)
        onProgress("Downloading the scene file…")
        val spz = SceneFileStore.ensureSceneFile(context, item) { step, read, total ->
            onProgress(
                if (total > 0) {
                    "$step ${formatBytesForError(read)} of ${formatBytesForError(total)}"
                } else {
                    step
                },
            )
        }
        var texture: File? = null
        var textureName = "texture.webp"
        if (sceneTextureExpected(item)) {
            onProgress("Downloading the scene texture…")
            val acquired = acquireSceneTexture(context, item, tempDir) { read, total ->
                onProgress(
                    "Downloading the scene texture… ${formatBytesForError(read)}" +
                        if (total > 0) " of ${formatBytesForError(total)}" else "",
                )
            }
            texture = acquired.first
            textureName = acquired.second
        }
        if (destination == UploadDestination.TELEGRAM) {
            listOf(spz, texture).filterNotNull().forEach { part ->
                if (part.length() > TELEGRAM_GETFILE_MAX_BYTES) {
                    throw ImgVaultException(
                        "Telegram cannot take this scene part: " +
                            "${formatBytesForError(part.length())} is over its " +
                            "${formatBytesForError(TELEGRAM_GETFILE_MAX_BYTES)} document limit.",
                    )
                }
            }
        }
        val spzName = item.fileName.takeIf { it.endsWith(".spz", ignoreCase = true) }
            ?: "${sanitizeMediaFileName(item.title).ifBlank { "scene" }}.spz"
        onProgress("Uploading the scene to $label…")
        return uploadSceneHostCopy(
            destination = destination,
            spzFile = spz,
            spzFileName = spzName,
            textureFile = texture,
            textureFileName = textureName,
            title = item.title.ifBlank { spzName },
            settings = ServiceLocator.settings,
            http = ServiceLocator.http,
            teraBoxUploader = ServiceLocator.teraBoxUploader,
            onProgress = { uploaded, total ->
                val percent = if (total > 0) uploaded * 100 / total else 0
                onProgress("Uploading the scene to $label… $percent%")
            },
            onPhase = { phase -> onProgress(phase) },
        )
    }

    /** the texture bytes, from a host file id first, else the stored direct link */
    private suspend fun acquireSceneTexture(
        context: Context,
        item: MediaItem,
        tempDir: File,
        onBytes: (Long, Long) -> Unit,
    ): Pair<File, String> {
        val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
        var textureName = "texture.webp"
        var url = ""
        var sourceLabel = ""
        for ((host, value) in sceneFiles) {
            if (host == "host") continue
            val texture = value.asJsonObjectOrEmpty()["texture"].asJsonObjectOrEmpty()
            val fileId = texture["fileId"].asTextOrEmpty()
            if (fileId.isEmpty()) continue
            textureName = texture["filename"].asTextOrEmpty().ifEmpty { textureName }
            url = when (host.lowercase()) {
                "telegram" -> telegramFileUrl(fileId, item.textureFileSize)
                "udrop" -> {
                    val settings = ServiceLocator.settings
                    UDropUploader(
                        ServiceLocator.http,
                        settings.udropKey1.orEmpty(),
                        settings.udropKey2.orEmpty(),
                    ).downloadUrlFor(fileId)
                }
                "terabox" -> mintTeraBoxById(context, fileId, textureName)
                else -> ""
            }
            if (url.isNotEmpty()) {
                sourceLabel = hostLabel(host)
                break
            }
        }
        if (url.isEmpty()) {
            val topLevelId = item.extra["sceneTextureFileId"].asTextOrEmpty()
            val primary = sceneHostKey(item)
            if (topLevelId.isNotEmpty() && primary.isNotEmpty()) {
                url = when (primary) {
                    "telegram" -> telegramFileUrl(topLevelId, item.textureFileSize)
                    "udrop" -> {
                        val settings = ServiceLocator.settings
                        UDropUploader(
                            ServiceLocator.http,
                            settings.udropKey1.orEmpty(),
                            settings.udropKey2.orEmpty(),
                        ).downloadUrlFor(topLevelId)
                    }
                    "terabox" -> mintTeraBoxById(context, topLevelId, textureName)
                    else -> ""
                }
                if (url.isNotEmpty()) sourceLabel = hostLabel(primary)
            }
        }
        if (url.isEmpty()) {
            val direct = item.textureUrl.trim()
            if (direct.startsWith("http") && !isTelegramPostPageUrl(direct)) {
                url = direct
                sourceLabel = "the stored texture link"
            }
        }
        if (url.isEmpty()) {
            throw ImgVaultException(
                "The scene texture cannot be recovered from the stored links — " +
                    "refusing to upload a degraded scene without it.",
            )
        }
        val file = File(tempDir, textureName)
        downloadValidated(url, sourceLabel, file, item.textureFileSize, onBytes)
        return file to textureName
    }

    private suspend fun mintTeraBox(context: Context, item: MediaItem): String {
        suspend fun mintOnce(): TeraBoxMintOutcome =
            ServiceLocator.teraBoxClient.resolveDlinkDetailed(
                fsId = item.teraboxFsId,
                fileName = item.fileName.ifEmpty { item.title },
                knownPath = item.teraboxPath,
            )
        return mintWithRefresh(context, ::mintOnce)
    }

    private suspend fun mintTeraBoxById(
        context: Context,
        fsId: String,
        fileName: String,
    ): String {
        suspend fun mintOnce(): TeraBoxMintOutcome =
            ServiceLocator.teraBoxClient.resolveDlinkDetailed(
                fsId = fsId,
                fileName = fileName,
                knownPath = "",
            )
        return mintWithRefresh(context, ::mintOnce)
    }

    private suspend fun mintWithRefresh(
        context: Context,
        mintOnce: suspend () -> TeraBoxMintOutcome,
    ): String {
        var outcome = mintOnce()
        val failed = outcome as? TeraBoxMintOutcome.Failed
        if (failed != null && (failed.needsVerify || failed.needsLogin)) {
            val refreshed = runCatchingCancellable {
                ServiceLocator.teraBoxSessionRefresher.refresh(context)
            }.getOrDefault(false)
            if (refreshed) outcome = mintOnce()
        }
        return when (outcome) {
            is TeraBoxMintOutcome.Success -> outcome.url
            is TeraBoxMintOutcome.Failed -> throw ImgVaultException(
                "The surviving TeraBox copy could not be read: ${outcome.message}",
            )
        }
    }

    /** Bot API getFile → file URL; the token never reaches a message or log */
    private fun telegramFileUrl(fileId: String, sizeBytes: Long?): String {
        if (sizeBytes != null && sizeBytes > TELEGRAM_GETFILE_MAX_BYTES) {
            throw ImgVaultException(
                "The Telegram copy is ${formatBytesForError(sizeBytes)} — the Bot API " +
                    "reads files back only up to " +
                    "${formatBytesForError(TELEGRAM_GETFILE_MAX_BYTES)}.",
            )
        }
        val token = ServiceLocator.settings.telegramBotToken
            ?: throw ImgVaultException(
                "The surviving copy lives on Telegram, but no bot token is " +
                    "configured. Add it in Settings.",
            )
        val encoded = URLEncoder.encode(fileId, "UTF-8")
        val request = Request.Builder()
            .url("https://api.telegram.org/bot$token/getFile?file_id=$encoded")
            .get()
            .build()
        val body = ServiceLocator.http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful && text.isEmpty()) {
                throw ImgVaultException(
                    "Telegram getFile failed (HTTP ${response.code}).",
                )
            }
            text
        }
        val root = runCatching { Json.parseToJsonElement(body).asJsonObjectOrEmpty() }
            .getOrElse {
                throw ImgVaultException("Telegram getFile answered with something that is not JSON")
            }
        if (root["ok"].asTextOrEmpty() != "true") {
            val description = root["description"].asTextOrEmpty().ifEmpty { "unknown error" }
            throw ImgVaultException("Telegram refused to hand over the file: $description")
        }
        val filePath = root["result"].asJsonObjectOrEmpty()["file_path"].asTextOrEmpty()
        if (filePath.isEmpty()) {
            throw ImgVaultException("Telegram did not return a file path for the file")
        }
        return "https://api.telegram.org/file/bot$token/$filePath"
    }

    /**
     * Stream source bytes to [target], refusing an HTML page or an
     * empty body — a watch/download page must never be uploaded as
     * media. [expectedBytes] (scene parts) must match exactly.
     */
    private suspend fun downloadValidated(
        url: String,
        sourceLabel: String,
        target: File,
        expectedBytes: Long?,
        onBytes: (Long, Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).get().build()
        val part = File(target.parentFile, target.name + ".part")
        try {
            ServiceLocator.http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ImgVaultException(
                        "$sourceLabel answered HTTP ${response.code} for the " +
                            "surviving copy — the stored link may be expired " +
                            "or the file removed.",
                    )
                }
                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.contains("text/html", ignoreCase = true)) {
                    throw ImgVaultException(
                        "$sourceLabel served an HTML page, not the file — " +
                            "the stored link is a watch/download page.",
                    )
                }
                val body = response.body ?: throw ImgVaultException(
                    "$sourceLabel returned no body for the surviving copy.",
                )
                val total = body.contentLength().takeIf { it > 0 }
                    ?: expectedBytes ?: -1L
                var read = 0L
                body.byteStream().use { input ->
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            read += count
                            onBytes(read, total)
                        }
                    }
                }
                if (read <= 0L) {
                    throw ImgVaultException(
                        "The surviving copy from $sourceLabel came back empty.",
                    )
                }
                val head = part.inputStream().use { input ->
                    val bytes = ByteArray(200)
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = input.read(bytes, offset, bytes.size - offset)
                        if (count < 0) break
                        offset += count
                    }
                    bytes.copyOf(offset)
                }
                val headText = head.decodeToString().trimStart()
                if (headText.startsWith("<!DOCTYPE", ignoreCase = true) ||
                    headText.startsWith("<html", ignoreCase = true)
                ) {
                    throw ImgVaultException(
                        "$sourceLabel served an HTML page, not the file — " +
                            "the stored link is a watch/download page.",
                    )
                }
                if (expectedBytes != null && expectedBytes > 0 && read != expectedBytes) {
                    throw ImgVaultException(
                        "The file from $sourceLabel is $read bytes but the item " +
                            "stores $expectedBytes — refusing to upload the wrong file.",
                    )
                }
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
        } catch (error: Exception) {
            part.delete()
            throw error
        }
    }

    private fun retryFileName(item: MediaItem, sourceUrl: String): String {
        if (item.fileName.isNotBlank()) return item.fileName
        val extension = sourceUrl.substringBefore('?')
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.length in 2..5 && it.all { c -> c.isLetterOrDigit() } }
            ?: when (item.mediaKind) {
                "video" -> "mp4"
                "audio" -> "mp3"
                else -> "jpg"
            }
        val base = sanitizeMediaFileName(item.title).ifBlank { "file" }
        return if (base.endsWith(".$extension", ignoreCase = true)) {
            base
        } else {
            "$base.$extension"
        }
    }
}
