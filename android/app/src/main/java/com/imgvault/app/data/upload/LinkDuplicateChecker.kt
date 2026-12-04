package com.imgvault.app.data.upload

/**
 * Link-duplicate check at intake (1.0.50) — the gap the 1.0.42 duplicate
 * check left: a re-shared LINK was only caught at upload time, after the
 * extractor had already re-downloaded the file. This check runs in
 * [UploadQueue.enqueueShare] BEFORE any extraction or download.
 *
 * The rule is the extension's `hasSavedLinkByUrl` / `hasSavedLinkByUrlNeon`
 * (`nextgen-extension/src/utils/storage.js:1026` / `:2576`, called from
 * `background.js:724`): the target URL canonicalized with
 * [canonicalizeLinkUrl] — the extension's `canonicalizeLinkUrl`
 * (storage.js:1062: drop the fragment, lowercase the host, drop tracking
 * params, normalise default ports, strip a trailing slash) — compared
 * against each saved link row's `link_url`, `source_page_url` and stored
 * `link_url_canonical`.
 *
 * Active rows only, on both sides, exactly like the extension: the Neon
 * query filters `deleted_at is null`, so a TRASHED link does NOT block a
 * re-share; the queue side only counts rows still in flight (QUEUED /
 * EXTRACTING / UPLOADING) — a FAILED row is a retry, not a block, and a
 * DONE row's gallery row is Neon's job to catch. Vaulted link rows never
 * count either (the extension skips them in both backends).
 *
 * Pure Kotlin — no Android APIs, no network — so the rules are pinned by
 * JVM unit tests (`LinkDuplicateCheckerTest`), not by a live gallery.
 */

/** Thrown at intake when the shared link is already saved — loud, no re-download. */
class LinkAlreadySavedException(message: String) : Exception(message)

/** One active Neon link row, as the dup check reads it. */
data class SavedLinkRow(
    val linkUrl: String,
    val sourcePageUrl: String,
    val linkUrlCanonical: String,
    val isVaulted: Boolean,
)

/**
 * The extension's `hasSavedLinkByUrlNeon`, pure: the target canonicalized
 * the same way, compared against each active link row's link_url,
 * source_page_url and stored link_url_canonical (the stored canonical is
 * compared as-is, exactly like the extension — it was canonicalized
 * when the row was written).
 */
fun isSavedLink(targetUrl: String, rows: List<SavedLinkRow>): Boolean {
    val target = targetUrl.trim()
    if (target.isEmpty()) return false
    val canonicalTarget = canonicalizeLinkUrl(target)
    return rows.any { row ->
        if (row.isVaulted) return@any false
        canonicalizeLinkUrl(row.linkUrl) == canonicalTarget ||
            canonicalizeLinkUrl(row.sourcePageUrl) == canonicalTarget ||
            row.linkUrlCanonical == canonicalTarget
    }
}

/**
 * A queue row already holding this link — active rows only. A FAILED row
 * is a retry, not a block (its extraction failed or its upload failed,
 * so re-sharing must be allowed); a DONE row's gallery row is Neon's job
 * to catch. QUEUED / EXTRACTING / UPLOADING means the link is still in
 * flight, so sharing it again would extract and download it twice.
 */
fun findQueuedLinkDuplicate(url: String, queued: List<QueuedUpload>): QueuedUpload? {
    val target = url.trim()
    if (target.isEmpty() || !isRealHttpUrl(target)) return null
    val canonicalTarget = canonicalizeLinkUrl(target)
    return queued.firstOrNull { item ->
        item.isLinkOnly &&
            item.status in setOf(UploadStatus.QUEUED, UploadStatus.EXTRACTING, UploadStatus.UPLOADING) &&
            isRealHttpUrl(item.sourceText) &&
            canonicalizeLinkUrl(item.sourceText) == canonicalTarget
    }
}
