package com.imgvault.app.data.upload

import com.imgvault.app.data.landingSeedHash
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.resolve.ResolveHostFile
import java.time.Instant

/**
 * DONE-queue verification, pure half (1.0.104).
 *
 * The 1.0.103 invariant (success = a visible gallery row carrying
 * the uploaded content) is enforced retroactively on rows that
 * already say DONE: a DONE row the user cannot retry (payload
 * dropped on success) must not stand as a false success. The sweep
 * ([DoneQueueHealSweep]) verifies every DONE row against fresh
 * gallery rows; an unhealthy one heals from the host listing
 * (orphan file, incl. the `(1)` rename variant) or flips to a loud
 * needs-attention FAILED with a Repair action. No retry, no
 * re-share, no manual step.
 *
 * Audit (2027-01-01): a pre-1.0.104 DONE row retains title,
 * fileName, mimeType, sizeBytes, sourceText (the shared link),
 * destinations, collection/tags and heartbeatAtMs (when DONE was
 * written) — but NO sha256, NO host result (path/fs_id/url) and NO
 * gallery row id. From 1.0.104 the worker also stores
 * landedGalleryId + landedSha256, so future DONE rows verify
 * exactly; older rows verify by queue-derived id + size, and heal
 * by filename-variant + size against the host listing.
 */

enum class DoneQueueHealth {
    /** visible row carrying the uploaded content exists */
    HEALTHY,

    /** user trashed / vaulted it after the upload landed — their call */
    SETTLED_AFTER_DONE,

    /** no visible row carries the uploaded content — heal or flip loud */
    UNHEALTHY,

    /** not judged (vault upload, link-only row) */
    SKIPPED,
}

data class DoneQueueVerdict(
    val health: DoneQueueHealth,
    val reason: String = "",
    /** the related row the verdict rests on, when one exists */
    val relatedRow: MediaItem? = null,
)

/** the gallery ids one queue row's upload may have landed under */
fun doneQueueRelatedIds(item: QueuedUpload): List<String> =
    listOf(item.landedGalleryId, "android-share-${item.id}")
        .filter { it.isNotBlank() }
        .distinct()

private fun isRelatedRow(item: QueuedUpload, row: MediaItem): Boolean {
    if (row.id in doneQueueRelatedIds(item)) return true
    if (row.id.startsWith("android-share-${item.id}-")) return true
    val sha = item.landedSha256.trim()
    return sha.isNotEmpty() && row.sha256.trim().equals(sha, ignoreCase = true)
}

private fun rowCarriesUpload(item: QueuedUpload, row: MediaItem): Boolean {
    val sha = item.landedSha256.trim()
    if (sha.isNotEmpty() && row.sha256.isNotBlank() &&
        !row.sha256.trim().equals(sha, ignoreCase = true)
    ) {
        return false
    }
    if (item.sizeBytes > 0 && row.fileSize != null &&
        row.fileSize != item.sizeBytes
    ) {
        return false
    }
    return true
}

/** epoch ms of an ISO deleted_at, null when unparseable/blank */
fun deletedAtMs(deletedAt: String): Long? =
    runCatching { Instant.parse(deletedAt.trim()).toEpochMilli() }.getOrNull()

/**
 * Judge one DONE row against fresh gallery rows (gallery + trash +
 * vault). Timing is the intent signal: a row trashed AFTER the
 * DONE write is the user disposing of a landed item (settled,
 * never resurrected); a row trashed BEFORE the DONE write means
 * the upload landed after the trash — the Dodo case, where the
 * trashed row is the earlier wrong content and the uploaded
 * correct content has no visible row.
 */
fun judgeDoneQueueItem(
    item: QueuedUpload,
    rows: List<MediaItem>,
): DoneQueueVerdict {
    // vault uploads land in the vault, not the gallery. A DONE
    // link row DID produce a file (extraction ran), so isLinkOnly
    // (localFileName blank on some extracted rows) must not skip it
    if (item.uploadToVault) {
        return DoneQueueVerdict(DoneQueueHealth.SKIPPED, "not a gallery upload")
    }
    val related = rows.filter { isRelatedRow(item, it) }
    val visible = related.firstOrNull {
        it.deletedAt.isEmpty() && !it.isVaulted && rowCarriesUpload(item, it)
    }
    if (visible != null) {
        return DoneQueueVerdict(DoneQueueHealth.HEALTHY, relatedRow = visible)
    }
    val vaulted = related.firstOrNull { it.isVaulted && it.deletedAt.isEmpty() }
    if (vaulted != null) {
        return DoneQueueVerdict(
            DoneQueueHealth.SETTLED_AFTER_DONE,
            "item is in the Secret Vault",
            vaulted,
        )
    }
    val trashed = related.filter { it.deletedAt.isNotEmpty() }
    if (trashed.isNotEmpty() && item.heartbeatAtMs > 0) {
        val trashedAfterDone = trashed.all { row ->
            val at = deletedAtMs(row.deletedAt)
            at != null && at > item.heartbeatAtMs
        }
        if (trashedAfterDone) {
            return DoneQueueVerdict(
                DoneQueueHealth.SETTLED_AFTER_DONE,
                "item was moved to trash after the upload",
                trashed.first(),
            )
        }
    }
    val reason = when {
        related.isEmpty() ->
            "no gallery row exists for this uploaded item"
        trashed.isNotEmpty() ->
            "the only gallery row is in trash from before this upload " +
                "finished, so the uploaded content is not in the gallery"
        else ->
            "the gallery row does not carry the uploaded content " +
                "(size/hash mismatch)"
    }
    return DoneQueueVerdict(
        DoneQueueHealth.UNHEALTHY,
        reason,
        related.firstOrNull(),
    )
}

/**
 * Host filename variants of one uploaded name: the exact name and
 * the rename-on-conflict copies (`name (1).ext`, `name (2).ext`, …)
 * a host creates when the exact path already exists (TeraBox
 * create rtype=1). Case-insensitive, extension preserved.
 */
fun hostNameVariantMatches(uploadedName: String, listedName: String): Boolean {
    val uploaded = uploadedName.trim()
    val listed = listedName.trim()
    if (uploaded.isEmpty() || listed.isEmpty()) return false
    if (uploaded.equals(listed, ignoreCase = true)) return true
    val stem = uploaded.substringBeforeLast('.', uploaded)
    val ext = uploaded.substringAfterLast('.', "")
    val pattern = if (ext.isEmpty()) {
        Regex("^${Regex.escape(stem)} \\(\\d+\\)$", RegexOption.IGNORE_CASE)
    } else {
        Regex(
            "^${Regex.escape(stem)} \\(\\d+\\)\\.${Regex.escape(ext)}$",
            RegexOption.IGNORE_CASE,
        )
    }
    return pattern.matches(listed)
}

/**
 * Orphan host files that could be this DONE row's uploaded copy:
 * same destination the row picked, filename variant of the
 * uploaded name (the TeraBox-sanitized name counts too), and the
 * listed size equal to the queue size when the listing has a size.
 */
fun doneHealCandidates(
    item: QueuedUpload,
    orphans: List<ResolveHostFile>,
): List<ResolveHostFile> {
    val names = listOf(
        item.fileName,
        com.imgvault.app.core.terabox.sanitizeTeraBoxFileName(item.fileName),
    ).distinct()
    return orphans.filter { file ->
        file.destination in item.effectiveDestinations &&
            names.any { hostNameVariantMatches(it, file.name) } &&
            (file.sizeBytes == null || item.sizeBytes <= 0 ||
                file.sizeBytes == item.sizeBytes)
    }
}

/**
 * The deterministic heal row id: same queue row + same host file
 * always lands on the same id, so a repeated sweep upserts the
 * healed row instead of duplicating it.
 */
fun doneHealRowId(item: QueuedUpload, file: ResolveHostFile): String =
    "android-share-${item.id}-heal-" +
        landingSeedHash("${file.hostKey}|${file.key}|${file.path}|${file.name}")
            .take(12)

/** the queue result text naming a heal — never silent */
fun doneHealNote(file: ResolveHostFile): String =
    "Healed missing gallery item — the uploaded ${file.hostKey} copy " +
        "(\"${file.displayName}\") had no gallery row, so one was " +
        "created from it. Nothing was re-uploaded."

/**
 * The loud needs-attention error replacing a false success. Names
 * exactly what is missing and the Repair path (re-download from
 * the stored shared link when one exists, else re-share).
 */
fun doneNeedsAttentionError(
    item: QueuedUpload,
    reason: String,
    detail: String,
): String {
    val repair = if (extractFirstUrl(item.sourceText) != null) {
        "Tap Repair to re-download it from the shared link and upload it again."
    } else {
        "This row has no shared link to re-download from — re-share the file."
    }
    return "Needs attention: this upload reported success, but $reason. " +
        "$detail $repair"
}
