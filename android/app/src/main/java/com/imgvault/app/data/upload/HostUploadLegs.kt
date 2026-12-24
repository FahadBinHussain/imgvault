package com.imgvault.app.data.upload

import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.terabox.TeraBoxUploader
import com.imgvault.app.data.ImgVaultException
import java.io.File
import okhttp3.OkHttpClient

/**
 * One landed host copy (parity #7 multi-host upload, #14 detail
 * retry): everything the gallery row needs to name, open, download
 * and later delete that copy. The upload legs below are the ONE
 * path both the queue worker and the detail missing-host retry
 * run — a copy uploaded from detail is shaped exactly like a copy
 * uploaded from the queue.
 */
data class UploadedHostCopy(
    val destination: UploadDestination,
    val url: String = "",
    val watchUrl: String = "",
    val directUrl: String = "",
    val displayUrl: String = "",
    val thumbUrl: String = "",
    val deleteUrl: String = "",
    val fileId: String = "",
    val messageId: Long = 0L,
    val teraboxPath: String = "",
    val teraboxFsId: String = "",
    // scene bundle parts on this host (parity #1/#7)
    val sceneSpzUrl: String = "",
    val sceneTextureUrl: String = "",
    val sceneSpzFileId: String = "",
    val sceneSpzMessageId: Long = 0L,
    val sceneTextureFileId: String = "",
    val sceneTextureMessageId: Long = 0L,
) {
    val hostKey: String get() = destination.hostKey
}

/** upload one file to one host; throws loudly naming the missing key/step */
suspend fun uploadHostCopy(
    destination: UploadDestination,
    file: File,
    fileName: String,
    mimeType: String,
    title: String,
    settings: SettingsRepository,
    http: OkHttpClient,
    teraBoxUploader: TeraBoxUploader,
    onProgress: suspend (uploaded: Long, total: Long) -> Unit = { _, _ -> },
    onPhase: suspend (String) -> Unit = {},
): UploadedHostCopy = when (destination) {
    UploadDestination.TERABOX -> {
        val result = teraBoxUploader.uploadFile(file, fileName, onProgress, onPhase)
        UploadedHostCopy(
            destination = destination,
            watchUrl = "https://www.terabox.com/main?category=all&path=${result.path}",
            directUrl = result.dlink,
            thumbUrl = result.thumbUrl,
            fileId = result.fsId,
            teraboxPath = result.path,
            teraboxFsId = result.fsId,
        )
    }
    UploadDestination.TELEGRAM -> {
        val token = settings.telegramBotToken
            ?: throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        val channel = settings.telegramChannel
            ?: throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        val result = TelegramUploader(http).upload(
            token = token,
            channelId = channel,
            file = file,
            fileName = fileName,
            mimeType = mimeType,
            caption = title,
            onProgress = onProgress,
        )
        UploadedHostCopy(
            destination = destination,
            watchUrl = result.watchUrl,
            directUrl = result.directUrl,
            thumbUrl = result.thumbUrl,
            fileId = result.fileId,
            messageId = result.messageId,
        )
    }
    UploadDestination.IMGBB -> {
        val apiKey = settings.imgbbApiKey
            ?: throw ImgVaultException("No ImgBB API key is configured — add it in Settings.")
        val result = ImgbbUploader(http).uploadImage(apiKey, file, onProgress)
        UploadedHostCopy(
            destination = destination,
            url = result.url,
            directUrl = result.displayUrl,
            displayUrl = result.displayUrl,
            thumbUrl = result.thumbUrl,
            deleteUrl = result.deleteUrl,
        )
    }
    UploadDestination.PIXVID -> {
        val apiKey = settings.pixvidApiKey
            ?: throw ImgVaultException("No Pixvid API key is configured — add it in Settings.")
        val result = PixvidUploader(http, apiKey).uploadImage(file, fileName, onProgress)
        UploadedHostCopy(
            destination = destination,
            url = result.url,
            directUrl = result.displayUrl,
            displayUrl = result.displayUrl,
            deleteUrl = result.deleteUrl,
        )
    }
    UploadDestination.FILEMOON -> {
        val apiKey = settings.filemoonApiKey
            ?: throw ImgVaultException("No Filemoon API key is configured — add it in Settings.")
        val result = FilemoonUploader(http, apiKey).uploadVideo(file, fileName, onProgress)
        UploadedHostCopy(
            destination = destination,
            watchUrl = result.watchUrl,
            directUrl = result.directUrl,
            fileId = result.filecode,
        )
    }
    UploadDestination.UDROP -> {
        val key1 = settings.udropKey1
            ?: throw ImgVaultException("No uDrop key 1 is configured — add it in Settings.")
        val key2 = settings.udropKey2
            ?: throw ImgVaultException("No uDrop key 2 is configured — add it in Settings.")
        val result = UDropUploader(http, key1, key2).uploadVideo(file, fileName, onProgress)
        UploadedHostCopy(
            destination = destination,
            watchUrl = result.watchUrl,
            directUrl = result.directUrl,
            deleteUrl = result.deleteUrl,
            fileId = result.fileId,
        )
    }
}

/**
 * Upload a scene bundle (.spz + optional texture) to one 3D host.
 * The copy carries the scene part URLs/ids plus the host's own
 * watch/direct shape, so detail and delete read it like any copy.
 */
suspend fun uploadSceneHostCopy(
    destination: UploadDestination,
    spzFile: File,
    spzFileName: String,
    textureFile: File?,
    textureFileName: String,
    title: String,
    settings: SettingsRepository,
    http: OkHttpClient,
    teraBoxUploader: TeraBoxUploader,
    onProgress: suspend (uploaded: Long, total: Long) -> Unit = { _, _ -> },
    onPhase: suspend (String) -> Unit = {},
): UploadedHostCopy {
    val parts = if (textureFile != null) 2 else 1
    fun partProgress(part: Int): suspend (Long, Long) -> Unit = { uploaded, total ->
        // report in whole-bundle units so the caller sees one bar
        val fraction = if (total > 0) uploaded.toDouble() / total else 0.0
        onProgress(((part + fraction) * 1000).toLong(), (parts * 1000).toLong())
    }
    return when (destination) {
        UploadDestination.UDROP -> {
            val key1 = settings.udropKey1
                ?: throw ImgVaultException("No uDrop key 1 is configured — add it in Settings.")
            val key2 = settings.udropKey2
                ?: throw ImgVaultException("No uDrop key 2 is configured — add it in Settings.")
            val uploader = UDropUploader(http, key1, key2)
            val spz = uploader.uploadVideo(spzFile, spzFileName, partProgress(0))
            val texture = textureFile?.let {
                uploader.uploadVideo(it, textureFileName, partProgress(1))
            }
            UploadedHostCopy(
                destination = destination,
                watchUrl = spz.watchUrl,
                directUrl = spz.directUrl,
                deleteUrl = spz.deleteUrl,
                fileId = spz.fileId,
                sceneSpzUrl = spz.directUrl.ifEmpty { spz.watchUrl },
                sceneTextureUrl = texture?.directUrl?.ifEmpty { texture.watchUrl }.orEmpty(),
                sceneSpzFileId = spz.fileId,
                sceneTextureFileId = texture?.fileId.orEmpty(),
            )
        }
        UploadDestination.TERABOX -> {
            val spz = teraBoxUploader.uploadFile(spzFile, spzFileName, partProgress(0), onPhase)
            val texture = textureFile?.let {
                teraBoxUploader.uploadFile(it, textureFileName, partProgress(1), onPhase)
            }
            UploadedHostCopy(
                destination = destination,
                watchUrl = "https://www.terabox.com/main?category=all&path=${spz.path}",
                directUrl = spz.dlink,
                thumbUrl = spz.thumbUrl,
                fileId = spz.fsId,
                teraboxPath = spz.path,
                teraboxFsId = spz.fsId,
                sceneSpzUrl = spz.dlink,
                sceneTextureUrl = texture?.dlink.orEmpty(),
                sceneSpzFileId = spz.fsId,
                sceneTextureFileId = texture?.fsId.orEmpty(),
            )
        }
        UploadDestination.TELEGRAM -> {
            val token = settings.telegramBotToken
                ?: throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
            val channel = settings.telegramChannel
                ?: throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
            val uploader = TelegramUploader(http)
            val spz = uploader.upload(
                token = token,
                channelId = channel,
                file = spzFile,
                fileName = spzFileName,
                mimeType = "model/spz",
                caption = title,
                onProgress = partProgress(0),
            )
            val texture = textureFile?.let {
                uploader.upload(
                    token = token,
                    channelId = channel,
                    file = it,
                    fileName = textureFileName,
                    mimeType = "image/webp",
                    caption = "$title texture",
                    onProgress = partProgress(1),
                )
            }
            UploadedHostCopy(
                destination = destination,
                watchUrl = spz.watchUrl,
                directUrl = spz.directUrl,
                thumbUrl = spz.thumbUrl,
                fileId = spz.fileId,
                messageId = spz.messageId,
                // telegram has no public direct column for documents —
                // the post page is the stored URL, the ids in
                // sceneFiles are the durable handle (extension shape)
                sceneSpzUrl = spz.watchUrl,
                sceneTextureUrl = texture?.watchUrl.orEmpty(),
                sceneSpzFileId = spz.fileId,
                sceneSpzMessageId = spz.messageId,
                sceneTextureFileId = texture?.fileId.orEmpty(),
                sceneTextureMessageId = texture?.messageId ?: 0L,
            )
        }
        else -> throw ImgVaultException(
            "${destination.name.lowercase()} cannot take a 3D scene — " +
                "pick uDrop, TeraBox or Telegram.",
        )
    }
}
