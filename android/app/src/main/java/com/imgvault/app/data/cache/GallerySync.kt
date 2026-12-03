package com.imgvault.app.data.cache

import com.imgvault.app.data.model.MediaItem

/**
 * What one background sync changed. Counts, not rows — the grid reads the
 * rows from the cache itself.
 */
data class GallerySyncOutcome(
    val inserted: Int,
    val updated: Int,
    val deleted: Int,
) {
    val changed: Int get() = inserted + updated + deleted
}

/** the delta a fresh Neon fetch implies for the cached rows */
data class GallerySyncDiff(
    val inserted: List<MediaItem>,
    val updated: List<MediaItem>,
    val deleteIds: List<String>,
) {
    /** everything the cache has to write */
    val upsert: List<MediaItem> get() = inserted + updated
    val isEmpty: Boolean get() = inserted.isEmpty() && updated.isEmpty() && deleteIds.isEmpty()
}

/**
 * The delta between the cached rows and a fresh fetch — pure, so the unit
 * tests pin it without a database.
 *
 * There is no `updated_at` to compare (the table does not carry one the
 * sync can trust), so "changed" means the row's content hash differs.
 * A cached id the fresh fetch no longer lists was deleted, trashed or
 * vaulted elsewhere — the fetch already filters `deleted_at is null`, so
 * the row leaves the cache. An id the fetch lists that the cache has
 * never seen is new.
 */
fun diffGallery(
    cachedHashes: Map<String, String>,
    fresh: List<MediaItem>,
): GallerySyncDiff {
    val freshById = fresh.associateBy { it.id }
    val inserted = mutableListOf<MediaItem>()
    val updated = mutableListOf<MediaItem>()
    for (item in fresh) {
        val cached = cachedHashes[item.id]
        when {
            cached == null -> inserted.add(item)
            cached != contentHashOf(item) -> updated.add(item)
        }
    }
    val deleteIds = cachedHashes.keys.filter { it !in freshById }
    return GallerySyncDiff(inserted, updated, deleteIds)
}
