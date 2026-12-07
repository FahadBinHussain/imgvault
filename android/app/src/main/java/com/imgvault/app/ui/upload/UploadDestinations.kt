package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.ProviderCatalog
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.destinationForHostKey
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.partitionHostsByUploadLimit

/**
 * One host radio in the upload modal: the destination, its label, and
 * why it cannot be picked (null when it can). A host with a blank key
 * is DISABLED with its reason, never hidden — the user sees what is
 * missing instead of wondering where the host went. The same goes for
 * a host whose published cap cannot take this file: the pre-upload
 * partition (`partitionHostsByUploadLimit`) disables it with the cap
 * named, so the pick never starts toward a host that will refuse it.
 */
data class DestinationOption(
    val destination: UploadDestination,
    val label: String,
    val disabledReason: String? = null,
) {
    val enabled: Boolean get() = disabledReason == null
}

/**
 * The modal's host list per kind — the order and the labels come from
 * the catalog ([ProviderCatalog], a port of
 * `packages/shared/providerCatalog.js`):
 * images = the catalog's image options, default first, with TeraBox
 * inserted before Telegram (the Android extra — the catalog lists
 * TeraBox as a video host only, and offering it for images is
 * pre-existing Android behaviour, kept, not removed);
 * videos = the catalog's video services in catalog order;
 * anything that is neither image nor video (a document, an audio
 * file) keeps the old TeraBox / Telegram list.
 *
 * `fileSizeBytes` / `fileName` / `mimeType` (0 / "" when the caller
 * does not know the file yet) feed the cap partition: a host that
 * cannot take this file shows disabled with the reason, never hidden.
 * `unknownKind` is a shared link with no file yet (1.0.59): the kind
 * is unknown, so the modal offers EVERY host — the image options
 * first, then the video-only hosts — with no cap partition at all
 * (size 0 / blank mime rejects nothing; the worker re-checks with the
 * real file after extraction).
 */
fun destinationsForKind(
    isVideo: Boolean,
    isImage: Boolean,
    hasPixvidKey: Boolean,
    hasImgbbKey: Boolean,
    hasFilemoonKey: Boolean,
    hasUdropKeys: Boolean,
    hasTelegramToken: Boolean,
    fileSizeBytes: Long = 0L,
    fileName: String = "",
    mimeType: String = "",
    unknownKind: Boolean = false,
): List<DestinationOption> {
    // every host the catalog knows, for the cap partition — a host
    // that cannot take this file is disabled with the cap named.
    val allDestinations = (ProviderCatalog.IMAGE_UPLOAD_SERVICES + ProviderCatalog.VIDEO_UPLOAD_SERVICES)
        .mapNotNull { destinationForHostKey(it.key) }
        .distinct()
    val rejected = partitionHostsByUploadLimit(
        allDestinations,
        fileSizeBytes,
        fileName,
        mimeType,
    ).rejected.associate { it.destination to it.reason }
    fun capReason(destination: UploadDestination): String? = rejected[destination]

    fun missingKeyReason(destination: UploadDestination): String? = when (destination) {
        UploadDestination.IMGBB -> if (hasImgbbKey) null else "No ImgBB API key in Settings"
        UploadDestination.PIXVID -> if (hasPixvidKey) null else "No Pixvid API key in Settings"
        UploadDestination.FILEMOON -> if (hasFilemoonKey) null else "No Filemoon API key in Settings"
        UploadDestination.UDROP -> if (hasUdropKeys) null else "No uDrop keys in Settings"
        UploadDestination.TELEGRAM -> if (hasTelegramToken) null else "No bot token in Settings"
        UploadDestination.TERABOX -> null
    }

    fun optionFor(destination: UploadDestination): DestinationOption {
        val label = ProviderCatalog.serviceForKey(destination.hostKey)?.label ?: destination.name
        return DestinationOption(
            destination = destination,
            label = label,
            disabledReason = missingKeyReason(destination) ?: capReason(destination),
        )
    }

    // Images: the catalog's image options (default first) with the
    // Android TeraBox extra slotted in before Telegram.
    val imageOrder = ProviderCatalog.IMAGE_SOURCE_OPTIONS.map { it.first }.toMutableList()
    val telegramIndex = imageOrder.indexOf("telegram")
    if ("terabox" !in imageOrder) {
        if (telegramIndex >= 0) imageOrder.add(telegramIndex, "terabox") else imageOrder.add("terabox")
    }
    val videoOrder = ProviderCatalog.VIDEO_UPLOAD_SERVICES.map { it.key }
    val keys = when {
        unknownKind -> (imageOrder + videoOrder).distinct()
        isImage -> imageOrder
        isVideo -> videoOrder
        else -> listOf("terabox", "telegram")
    }
    return keys.mapNotNull { destinationForHostKey(it) }.map { optionFor(it) }
}
