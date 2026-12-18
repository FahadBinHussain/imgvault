package com.imgvault.app.ui.gallery

import com.imgvault.app.core.settings.AppSettings
import com.imgvault.app.data.model.MediaItem

/**
 * The gallery's search, sort, kind and collection rules — pure, no Android
 * dependencies, so the JVM unit tests pin them without a database or a
 * ViewModel (`GalleryFilterTest`).
 *
 * Every rule is a port of the extension's `GalleryPage.jsx`, not a fresh
 * design:
 * - search fields: pageTitle, description, tags, sourceImageUrl,
 *   sourcePageUrl, linkUrl (`GalleryPage.jsx:920-932`) — Android also
 *   keeps fileName and linkUrlCanonical, which are the same row's own
 *   fields, so a query that matched before still matches.
 * - sort: the 7 modes in `SORT_OPTIONS` (`GalleryPage.jsx:130-139`) with
 *   the same keys — date from internalAddedTimestamp, title from
 *   pageTitle || fileName || linkUrl || sourcePageUrl, size from
 *   fileSize, kind from the media-kind order image < video < audio <
 *   link < scene (`GalleryPage.jsx:177-208`).
 * - kind: `getMediaItemKind` in `packages/shared/mediaFieldRegistry.js`
 *   — audio is checked BEFORE video (a song carries the video hosts'
 *   links), a 3D file or an spzUrl is a scene, a linkUrl is a link.
 * - collection: the extension filters by the route's collectionId
 *   (`GalleryPage.jsx:914-916`); the kind counts are taken over the
 *   searched set BEFORE the kind filter, exactly like the extension's
 *   `mediaFilterCounts` (`GalleryPage.jsx:934-952`).
 *
 * Search, sort and both filters run in memory over the loaded list — the
 * Room cache is the source of truth, never a second Neon query.
 */
object GalleryFilter {

    const val MEDIA_FILTER_ALL = "all"
    val MEDIA_FILTERS = listOf("all", "image", "video", "audio", "link", "scene")

    /** the extension's MEDIA_KIND_ORDER — the sort-by-kind order */
    val MEDIA_KIND_ORDER = mapOf(
        "image" to 0,
        "video" to 1,
        "audio" to 2,
        "link" to 3,
        "scene" to 4,
    )

    private val THREE_D_EXT_RE =
        Regex("\\.(glb|gltf|obj|fbx|stl|spz|3mf|usdz|usd|blend|dae|ply|abc|bvh)$", RegexOption.IGNORE_CASE)

    /**
     * The item's kind, ported from `getMediaItemKind`.
     *
     * The Android row has no `isAudio` column and no `_decryptedMeta`
     * (gallery rows are plaintext — vaulted rows never reach the gallery),
     * so those branches read `fileType` / `encryptedMimeType` instead.
     * An explicit `system` kind passes through — the gallery query
     * already excludes system rows, and no filter ever selects it, so it
     * only ever counts under "all".
     */
    fun MediaItem.mediaKind(): String {
        if (isSceneFile()) return "scene"
        val explicit = kind.trim().lowercase()
        val fileTypeLower = fileType.trim().lowercase()
        val hasVideoLinks = hasVideoLinks()
        if (explicit == "link" || explicit == "system") return explicit
        // heal (1.0.69): rows Android mis-kinded `image` before the
        // audio kind existed (mp3 file_type/name, no isAudio) read
        // as audio — MediaItem.isAudio carries the shared rule.
        // An image file_type still wins: a picture named like a
        // song is a picture.
        if (isAudio && !fileTypeLower.startsWith("image/")) return "audio"
        if (explicit == "image") return "image"
        if (explicit == "scene") return "scene"
        if (explicit == "audio") {
            return if (fileTypeLower.startsWith("image/") && !hasVideoLinks) "image" else "audio"
        }
        if (explicit == "video") {
            return if (fileTypeLower.startsWith("image/") && !hasVideoLinks) "image" else "video"
        }
        if (isLink || linkUrl.isNotEmpty() || linkUrlCanonical.isNotEmpty()) return "link"
        if (fileTypeLower.startsWith("image/") && !hasVideoLinks) return "image"
        if (fileTypeLower.startsWith("audio/") || encryptedMimeType.lowercase().startsWith("audio/")) {
            return "audio"
        }
        if (
            isVideo ||
            fileTypeLower.startsWith("video/") ||
            encryptedMimeType.lowercase().startsWith("video/") ||
            duration.isNotEmpty() ||
            hasVideoLinks
        ) {
            return "video"
        }
        return "image"
    }

    private fun MediaItem.isSceneFile(): Boolean =
        THREE_D_EXT_RE.containsMatchIn(fileName) ||
            fileType.trim().lowercase().startsWith("model/") ||
            fileType.trim().lowercase() == "model/gltf-binary" ||
            fileType.trim().lowercase() == "model/gltf+json" ||
            spzUrl.isNotEmpty()

    /**
     * Whether the item has any video-host link — the extension's
     * `hasAnyVideoProviderLink`, over the Android row's own fields.
     */
    fun MediaItem.hasVideoLinks(): Boolean =
        filemoonWatchUrl.isNotEmpty() ||
            filemoonDirectUrl.isNotEmpty() ||
            udropWatchUrl.isNotEmpty() ||
            udropDirectUrl.isNotEmpty() ||
            videoHosts.values.any { it.url.isNotEmpty() || it.directUrl.isNotEmpty() }

    /**
     * One search hit. The needle is lowercased and trimmed by the caller;
     * a blank needle matches everything, so an empty search box is the
     * unfiltered feed.
     */
    fun MediaItem.matchesQuery(needle: String): Boolean {
        val query = needle.trim().lowercase()
        if (query.isEmpty()) return true
        return pageTitle.lowercase().contains(query) ||
            description.lowercase().contains(query) ||
            tags.any { it.lowercase().contains(query) } ||
            sourceImageUrl.lowercase().contains(query) ||
            sourcePageUrl.lowercase().contains(query) ||
            linkUrl.lowercase().contains(query) ||
            linkUrlCanonical.lowercase().contains(query) ||
            fileName.lowercase().contains(query)
    }

    /**
     * Per-kind counts over the given list — call it on the searched set,
     * BEFORE the kind filter, so every chip shows how many items it
     * would show (the extension's `mediaFilterCounts`).
     */
    fun kindCounts(items: List<MediaItem>): Map<String, Int> {
        val counts = MEDIA_FILTERS.associateWith { 0 }.toMutableMap()
        for (item in items) {
            counts[MEDIA_FILTER_ALL] = (counts[MEDIA_FILTER_ALL] ?: 0) + 1
            val kind = item.mediaKind()
            if (kind in counts) counts[kind] = (counts[kind] ?: 0) + 1
        }
        return counts
    }

    /** one real tag and how many items carry it — the picker's row */
    data class TagCount(val tag: String, val count: Int)

    /**
     * Whether the item carries [tag] — exact, case-insensitive. A tag
     * filter is not a search: "cat" must not pull in "category" the
     * way the search box's substring match does.
     */
    fun MediaItem.hasTag(tag: String): Boolean {
        val needle = tag.trim().lowercase()
        if (needle.isEmpty()) return false
        return tags.any { it.trim().lowercase() == needle }
    }

    /**
     * The tag list, derived from the items themselves — never an
     * invented catalogue. Case variants of one tag ("Cat" / "cat")
     * are one row: the count adds up and the first-seen casing is
     * the label. Order: most-used first, then A–Z, so the picker
     * leads with the tags that actually hold things.
     */
    fun tagCounts(items: List<MediaItem>): List<TagCount> =
        tagCountsOf(items.map { it.tags })

    /** [tagCounts] over raw tag lists — the vault's decrypted tags ride the same rule */
    fun tagCountsOf(tagsPerItem: List<List<String>>): List<TagCount> {
        val byKey = LinkedHashMap<String, TagCount>()
        for (tags in tagsPerItem) {
            // one item counts once per tag, even if the row stored it twice
            val seenInItem = mutableSetOf<String>()
            for (raw in tags) {
                val tag = raw.trim()
                if (tag.isEmpty()) continue
                val key = tag.lowercase()
                if (!seenInItem.add(key)) continue
                val current = byKey[key]
                byKey[key] = TagCount(current?.tag ?: tag, (current?.count ?: 0) + 1)
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<TagCount> { it.count }.thenBy { it.tag.lowercase() },
        )
    }

    /**
     * The whole pipeline in the extension's order: collection scope,
     * then tag scope (parity #22 — the extension only searches tags;
     * Android adds the exact-tag scope its detail chips tap into),
     * then search, then kind, then sort. The caller takes the kind
     * counts from the searched list before this call if it shows them.
     */
    fun applyFilters(
        items: List<MediaItem>,
        query: String,
        sortOrder: String,
        mediaFilter: String,
        collectionId: String?,
        tag: String? = null,
    ): List<MediaItem> {
        require(mediaFilter in MEDIA_FILTERS) { "unknown media filter: $mediaFilter" }
        val collectionScoped = if (collectionId == null) {
            items
        } else {
            items.filter { it.collectionId == collectionId }
        }
        val scoped = if (tag.isNullOrBlank()) {
            collectionScoped
        } else {
            collectionScoped.filter { it.hasTag(tag) }
        }
        val searched = scoped.filter { it.matchesQuery(query) }
        val kindFiltered = if (mediaFilter == MEDIA_FILTER_ALL) {
            searched
        } else {
            searched.filter { it.mediaKind() == mediaFilter }
        }
        return sortMediaItems(kindFiltered, sortOrder)
    }

    /**
     * All 7 sort modes. Ties keep their input order (the extension's
     * `result || a.index - b.index` stable tie-break) — a sort must
     * never shuffle equal items on every recompute.
     *
     * The legacy stored value `"title"` (1.0.52 and earlier) sorts as
     * title A–Z; anything unknown sorts as newest, the extension's
     * default branch.
     */
    fun sortMediaItems(list: List<MediaItem>, sortOrder: String): List<MediaItem> {
        val indexed = list.withIndex()
        val comparator = Comparator<IndexedValue<MediaItem>> { a, b ->
            val result = when (sortOrder) {
                AppSettings.SORT_OLDEST -> a.value.sortDateKey().compareTo(b.value.sortDateKey())
                AppSettings.SORT_TITLE_ASC, AppSettings.SORT_TITLE ->
                    a.value.sortTitleKey().compareTo(b.value.sortTitleKey())
                AppSettings.SORT_TITLE_DESC ->
                    b.value.sortTitleKey().compareTo(a.value.sortTitleKey())
                AppSettings.SORT_SIZE_DESC ->
                    (b.value.fileSize ?: 0L).compareTo(a.value.fileSize ?: 0L)
                AppSettings.SORT_SIZE_ASC ->
                    (a.value.fileSize ?: 0L).compareTo(b.value.fileSize ?: 0L)
                AppSettings.SORT_KIND -> {
                    val aKind = MEDIA_KIND_ORDER[a.value.mediaKind()] ?: 99
                    val bKind = MEDIA_KIND_ORDER[b.value.mediaKind()] ?: 99
                    aKind.compareTo(bKind)
                }
                else -> b.value.sortDateKey().compareTo(a.value.sortDateKey())
            }
            if (result != 0) result else a.index.compareTo(b.index)
        }
        return indexed.sortedWith(comparator).map { it.value }
    }

    /**
     * The timestamps are ISO-8601 text, so a plain string compare is the
     * chronological order — no date parsing, no timezone surprises.
     */
    private fun MediaItem.sortDateKey(): String =
        internalAddedTimestamp.ifEmpty { creationDate }

    /** the extension's getSortableTitle, same fallback chain */
    private fun MediaItem.sortTitleKey(): String =
        pageTitle.ifEmpty { fileName }.ifEmpty { linkUrl }.ifEmpty { sourcePageUrl }
            .ifEmpty { "Untitled" }.lowercase()
}
