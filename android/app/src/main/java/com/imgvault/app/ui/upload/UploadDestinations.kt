package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.DESTINATION_SHEET_ORDER
import com.imgvault.app.data.upload.ProviderCatalog
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadKind
import com.imgvault.app.data.upload.capabilityLine
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.hostSupportsKind
import com.imgvault.app.data.upload.partitionHostsByUploadLimit
import com.imgvault.app.data.upload.unsupportedKindReason
import com.imgvault.app.data.upload.uploadKindOf

/**
 * One host row in the destination sheet: the destination, its label,
 * its capability line, and why it cannot be picked (null when it
 * can). A host that cannot take this item's kind, a host with a
 * blank key, and a host whose published cap cannot take this file
 * are all DISABLED with the reason named — never hidden (his order
 * Dec 18: the greying is automatic from the shared item's kind, a
 * video share greys ImgBB, an image share greys Filemoon).
 */
data class DestinationOption(
    val destination: UploadDestination,
    val label: String,
    val capabilityLine: String,
    val kindSupported: Boolean,
    val disabledReason: String? = null,
) {
    val enabled: Boolean get() = disabledReason == null
}

/**
 * The destination sheet's host list: EVERY host, always, in the
 * mockup's order ([DESTINATION_SHEET_ORDER]), driven by the one
 * generalized capability list (`HostCapabilities.kt`, derived from
 * [ProviderCatalog]). The item's kind decides the greying:
 * `unknownKind` is a shared link with no file yet (1.0.59) — the
 * kind is not known, so nothing greys on kind and no cap partition
 * runs (the worker re-checks with the real file after extraction,
 * and a picked host that then cannot take it fails loudly there).
 * A known file's kind comes from its mime/name ([uploadKindOf]);
 * the `isVideo`/`isImage` booleans stay as the caller's coarse
 * signal when the mime is blank.
 *
 * Reason priority: kind first (the host physically cannot take it),
 * then the missing key, then the size cap.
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
    val kind = when {
        unknownKind -> UploadKind.UNKNOWN
        else -> uploadKindOf(mimeType, fileName).let { detected ->
            // a nameless/generic-mime share still carries the
            // caller's coarse signal — trust it over OTHER
            if (detected != UploadKind.OTHER) detected
            else if (isVideo) UploadKind.VIDEO
            else if (isImage) UploadKind.IMAGE
            else UploadKind.OTHER
        }
    }

    // the cap partition over every host — a host that cannot take
    // this file's SIZE is disabled with the cap named. Kind
    // rejection inside the partition (Filemoon non-video) is
    // superseded by the capability reason below, same verdict.
    val rejected = if (unknownKind) {
        emptyMap()
    } else {
        partitionHostsByUploadLimit(
            DESTINATION_SHEET_ORDER,
            fileSizeBytes,
            fileName,
            mimeType,
        ).rejected.associate { it.destination to it.reason }
    }

    fun missingKeyReason(destination: UploadDestination): String? = when (destination) {
        UploadDestination.IMGBB -> if (hasImgbbKey) null else "No ImgBB API key in Settings"
        UploadDestination.PIXVID -> if (hasPixvidKey) null else "No Pixvid API key in Settings"
        UploadDestination.FILEMOON -> if (hasFilemoonKey) null else "No Filemoon API key in Settings"
        UploadDestination.UDROP -> if (hasUdropKeys) null else "No uDrop keys in Settings"
        UploadDestination.TELEGRAM -> if (hasTelegramToken) null else "No bot token in Settings"
        UploadDestination.TERABOX -> null
    }

    return DESTINATION_SHEET_ORDER.map { destination ->
        val label = ProviderCatalog.serviceForKey(destination.hostKey)?.label ?: destination.name
        val kindReason = unsupportedKindReason(destination, kind)
        DestinationOption(
            destination = destination,
            label = label,
            capabilityLine = capabilityLine(destination),
            kindSupported = hostSupportsKind(destination, kind),
            disabledReason = kindReason
                ?: missingKeyReason(destination)
                ?: rejected[destination],
        )
    }
}
