package com.imgvault.app.ui.trash

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.ui.gallery.GalleryFilter
import com.imgvault.app.ui.gallery.GalleryFilter.matchesQuery
import com.imgvault.app.ui.gallery.GalleryFilter.mediaKind

/**
 * Trash search + kind filter (parity #29) — the gallery's rules
 * over trashed rows: same search fields, same kind derivation,
 * counts over the searched set before the kind filter. Pure.
 */
object TrashFilter {

    fun MediaItem.matchesTrashQuery(query: String): Boolean {
        if (matchesQuery(query)) return true
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return true
        return title.lowercase().contains(needle) ||
            id.lowercase().contains(needle)
    }

    fun kindCounts(items: List<MediaItem>, query: String): Map<String, Int> =
        GalleryFilter.kindCounts(items.filter { it.matchesTrashQuery(query) })

    fun apply(items: List<MediaItem>, query: String, kind: String): List<MediaItem> {
        require(kind in GalleryFilter.MEDIA_FILTERS) { "unknown media filter: $kind" }
        val searched = items.filter { it.matchesTrashQuery(query) }
        return if (kind == GalleryFilter.MEDIA_FILTER_ALL) {
            searched
        } else {
            searched.filter { it.mediaKind() == kind }
        }
    }

    /** toggle one id in a trash selection set */
    fun toggleSelection(selected: Set<String>, id: String): Set<String> =
        if (id in selected) selected - id else selected + id
}
