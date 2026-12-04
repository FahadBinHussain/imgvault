package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.UploadDestination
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
 * The modal's host list per kind — the extension's catalog lists
 * (`packages/shared/providerCatalog.js`):
 * images = pixvid, imgbb, telegram (`IMAGE_UPLOAD_SERVICES`);
 * videos = filemoon, udrop, terabox, telegram (`VIDEO_UPLOAD_SERVICES`).
 * Android also offers TeraBox for images (pre-existing behaviour —
 * kept, not removed). Anything that is neither image nor video
 * (a document, an audio file) keeps the old TeraBox / Telegram list.
 *
 * Order matches the extension's catalog order within each kind.
 *
 * `fileSizeBytes` / `fileName` / `mimeType` (0 / "" when the caller
 * does not know the file yet) feed the cap partition: a host that
 * cannot take this file shows disabled with the reason, never hidden.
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
): List<DestinationOption> {
    val rejected = partitionHostsByUploadLimit(
        listOf(
            UploadDestination.IMGBB,
            UploadDestination.PIXVID,
            UploadDestination.FILEMOON,
            UploadDestination.UDROP,
            UploadDestination.TERABOX,
            UploadDestination.TELEGRAM,
        ),
        fileSizeBytes,
        fileName,
        mimeType,
    ).rejected.associate { it.destination to it.reason }
    fun capReason(destination: UploadDestination): String? = rejected[destination]
    fun disabledReason(
        destination: UploadDestination,
        missingKeyReason: String?,
    ): String? = missingKeyReason ?: capReason(destination)
    val telegram = DestinationOption(
        destination = UploadDestination.TELEGRAM,
        label = "Telegram",
        disabledReason = disabledReason(
            UploadDestination.TELEGRAM,
            if (hasTelegramToken) null else "No bot token in Settings",
        ),
    )
    val terabox = DestinationOption(
        destination = UploadDestination.TERABOX,
        label = "TeraBox",
        disabledReason = capReason(UploadDestination.TERABOX),
    )
    return when {
        isImage -> listOf(
            DestinationOption(
                destination = UploadDestination.IMGBB,
                label = "ImgBB",
                disabledReason = disabledReason(
                    UploadDestination.IMGBB,
                    if (hasImgbbKey) null else "No ImgBB API key in Settings",
                ),
            ),
            DestinationOption(
                destination = UploadDestination.PIXVID,
                label = "Pixvid",
                disabledReason = disabledReason(
                    UploadDestination.PIXVID,
                    if (hasPixvidKey) null else "No Pixvid API key in Settings",
                ),
            ),
            terabox,
            telegram,
        )
        isVideo -> listOf(
            DestinationOption(
                destination = UploadDestination.FILEMOON,
                label = "Filemoon",
                disabledReason = disabledReason(
                    UploadDestination.FILEMOON,
                    if (hasFilemoonKey) null else "No Filemoon API key in Settings",
                ),
            ),
            DestinationOption(
                destination = UploadDestination.UDROP,
                label = "uDrop",
                disabledReason = disabledReason(
                    UploadDestination.UDROP,
                    if (hasUdropKeys) null else "No uDrop keys in Settings",
                ),
            ),
            terabox,
            telegram,
        )
        else -> listOf(terabox, telegram)
    }
}
