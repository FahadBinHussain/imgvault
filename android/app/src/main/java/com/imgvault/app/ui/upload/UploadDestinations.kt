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
    /** batch sheets: how many of the batch this host can take */
    val eligibleCount: Int = 1,
    val totalCount: Int = 1,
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

/** one file/link row's eligibility inputs for a batch sheet (parity #5) */
data class BatchDestinationItem(
    val isVideo: Boolean,
    val isImage: Boolean,
    val fileSizeBytes: Long = 0L,
    val fileName: String = "",
    val mimeType: String = "",
    val unknownKind: Boolean = false,
)

/**
 * The destination sheet's host list for a BATCH pick: a host is
 * selectable when it can take at least one file in the batch, and
 * its row says how many ("Image · 2 of 5 files") — per-file kind
 * greying stays automatic and honest when kinds differ. A host
 * that can take none is greyed with the reasons named. The worker
 * re-partitions per file, so a picked host never receives a kind
 * it cannot take.
 */
fun destinationsForBatch(
    items: List<BatchDestinationItem>,
    hasPixvidKey: Boolean,
    hasImgbbKey: Boolean,
    hasFilemoonKey: Boolean,
    hasUdropKeys: Boolean,
    hasTelegramToken: Boolean,
): List<DestinationOption> {
    require(items.isNotEmpty()) { "a batch sheet needs at least one item" }
    val perItem = items.map { item ->
        destinationsForKind(
            isVideo = item.isVideo,
            isImage = item.isImage,
            hasPixvidKey = hasPixvidKey,
            hasImgbbKey = hasImgbbKey,
            hasFilemoonKey = hasFilemoonKey,
            hasUdropKeys = hasUdropKeys,
            hasTelegramToken = hasTelegramToken,
            fileSizeBytes = item.fileSizeBytes,
            fileName = item.fileName,
            mimeType = item.mimeType,
            unknownKind = item.unknownKind,
        ).associateBy { it.destination }
    }
    return DESTINATION_SHEET_ORDER.map { destination ->
        val options = perItem.map { it.getValue(destination) }
        val eligible = options.count { it.enabled }
        val first = options.first()
        val reasons = options.mapNotNull { it.disabledReason }.distinct()
        DestinationOption(
            destination = destination,
            label = first.label,
            capabilityLine = if (items.size > 1 && eligible in 1 until items.size) {
                "${first.capabilityLine} · $eligible of ${items.size} files"
            } else {
                first.capabilityLine
            },
            kindSupported = options.any { it.kindSupported },
            disabledReason = if (eligible == 0) {
                reasons.joinToString(" · ").ifEmpty { "Cannot take these files" }
            } else {
                null
            },
            eligibleCount = eligible,
            totalCount = items.size,
        )
    }
}
