package com.imgvault.app.ui.share

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.download.bulkDownloadTarget
import com.imgvault.app.data.model.MediaItem

/** Share plain text (a public link, a source link) through the system sheet. */
fun shareText(context: Context, title: String, text: String): Boolean {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    return runCatching {
        context.startActivity(Intent.createChooser(intent, title))
        true
    }.getOrDefault(false)
}

/**
 * Share the item's actual file (parity #44): download the original
 * into cache with the downloader's validation, expose it through
 * FileProvider, and hand it to the system sheet. A TeraBox target
 * mints a fresh dlink first — the stored one is 8h-stale. Link
 * items share their URL as text. Failure throws with the reason;
 * nothing half-downloaded is shared.
 */
suspend fun shareItemFile(
    context: Context,
    item: MediaItem,
    imageProvider: String,
    videoProvider: String,
) {
    if (item.isLink) {
        val url = item.linkUrl.ifEmpty { item.sourcePageUrl }
        if (url.isEmpty()) {
            throw ImgVaultException("This link item has no URL stored — nothing to share.")
        }
        if (!shareText(context, item.title.ifEmpty { "ImgVault link" }, url)) {
            throw ImgVaultException("No app accepted the share — the link was not sent.")
        }
        return
    }
    val target = bulkDownloadTarget(item, imageProvider, videoProvider)
        ?: throw ImgVaultException(
            "No downloadable copy of this item is stored — there is no file to share.",
        )
    var url = target.url
    if (target.sourceKey == "terabox" &&
        (item.teraboxPath.isNotEmpty() || item.teraboxFsId.isNotEmpty())
    ) {
        when (val outcome = ServiceLocator.teraBoxClient.resolveDlinkDetailed(
            fsId = item.teraboxFsId,
            fileName = item.fileName,
            knownPath = item.teraboxPath,
        )) {
            is TeraBoxMintOutcome.Success -> url = outcome.url
            is TeraBoxMintOutcome.Failed -> throw ImgVaultException(
                "Could not get a fresh TeraBox download link to share: ${outcome.message}",
            )
        }
    }
    val cached = ServiceLocator.itemDownloader.downloadToCache(item, url, target.sourceKey)
    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        cached.file,
    )
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = cached.mimeType.ifBlank { "application/octet-stream" }
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, item.title.ifEmpty { cached.fileName })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(intent, "Share ${cached.fileName}").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(chooser)
}
