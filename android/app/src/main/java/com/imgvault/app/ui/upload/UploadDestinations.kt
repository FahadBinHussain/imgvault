package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.UploadDestination

/**
 * One host radio in the upload modal: the destination, its label, and
 * why it cannot be picked (null when it can). A host with a blank key
 * is DISABLED with its reason, never hidden — the user sees what is
 * missing instead of wondering where the host went.
 */
data class DestinationOption(
    val destination: UploadDestination,
    val label: String,
    val disabledReason: String? = null,
) {
    val enabled: Boolean get() = disabledReason == null
}

/**
 * The modal's host list per kind — the extension's catalog lists
 * (`packages/shared/providerCatalog.js`):
 * images = pixvid, imgbb, telegram (`IMAGE_UPLOAD_SERVICES`);
 * videos = filemoon, udrop, terabox, telegram (`VIDEO_UPLOAD_SERVICES`).
 * Android also offers TeraBox for images (pre-existing behaviour —
 * kept, not removed). Anything that is neither image nor video
 * (a document, an audio file) keeps the old TeraBox / Telegram list.
 *
 * Order matches the extension's catalog order within each kind.
 */
fun destinationsForKind(
    isVideo: Boolean,
    isImage: Boolean,
    hasPixvidKey: Boolean,
    hasImgbbKey: Boolean,
    hasFilemoonKey: Boolean,
    hasUdropKeys: Boolean,
    hasTelegramToken: Boolean,
): List<DestinationOption> {
    val telegram = DestinationOption(
        destination = UploadDestination.TELEGRAM,
        label = "Telegram",
        disabledReason = if (hasTelegramToken) null else "No bot token in Settings",
    )
    val terabox = DestinationOption(
        destination = UploadDestination.TERABOX,
        label = "TeraBox",
    )
    return when {
        isImage -> listOf(
            DestinationOption(
                destination = UploadDestination.IMGBB,
                label = "ImgBB",
                disabledReason = if (hasImgbbKey) null else "No ImgBB API key in Settings",
            ),
            DestinationOption(
                destination = UploadDestination.PIXVID,
                label = "Pixvid",
                disabledReason = if (hasPixvidKey) null else "No Pixvid API key in Settings",
            ),
            terabox,
            telegram,
        )
        isVideo -> listOf(
            DestinationOption(
                destination = UploadDestination.FILEMOON,
                label = "Filemoon",
                disabledReason = if (hasFilemoonKey) null else "No Filemoon API key in Settings",
            ),
            DestinationOption(
                destination = UploadDestination.UDROP,
                label = "uDrop",
                disabledReason = if (hasUdropKeys) null else "No uDrop keys in Settings",
            ),
            terabox,
            telegram,
        )
        else -> listOf(terabox, telegram)
    }
}
