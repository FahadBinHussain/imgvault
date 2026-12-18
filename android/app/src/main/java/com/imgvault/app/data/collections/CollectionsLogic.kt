package com.imgvault.app.data.collections

import com.imgvault.app.core.neon.asLongOrNull
import com.imgvault.app.core.neon.asTextOrEmpty
import kotlinx.serialization.json.JsonElement

/**
 * One collection — a named bucket of gallery items.
 *
 * Port of `packages/shared/collectionsLogic.js` (the single source of truth
 * the extension storage layer and the web /api/collections route share)
 * plus the extension's `createCollectionNeon` / `updateCollectionNeon` /
 * `deleteCollectionNeon` / `incrementCollectionCountNeon`
 * (`nextgen-extension/src/utils/storage.js:3079-3175`).
 *
 * A collection never owns its items: deleting one only nulls
 * `collection_id` on the members — the images stay in the gallery.
 * Counts are stored on the row (`image_count`) and move only through
 * item operations, clamped at zero.
 */
data class Collection(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val color: String = "",
    val imageCount: Int = 0,
    val createdAt: String = "",
    val updatedAt: String = "",
)

/** the fields a rename may change — null means "keep the current value" */
data class CollectionUpdates(
    val name: String? = null,
    val description: String? = null,
    val color: String? = null,
    val imageCount: Int? = null,
)

object CollectionsLogic {

    const val ID_PREFIX = "collection_"

    /**
     * The id of a new collection — the prefix plus the creation time in
     * milliseconds, exactly like the extension's `createCollectionId`
     * (`collection_<Date.now()>`). No UUIDs, no server round-trip: the id
     * is known before the insert runs.
     */
    fun createCollectionId(nowMillis: Long = System.currentTimeMillis()): String =
        "$ID_PREFIX$nowMillis"

    /**
     * The extension's name validation
     * (`collectionsLogic.js normalizeCollectionName`): a name is required
     * and is stored trimmed. Anything else — a blank string, only spaces,
     * not a string at all — throws instead of writing a nameless row.
     */
    fun normalizeCollectionName(name: String?): String {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) throw IllegalArgumentException("Collection name is required")
        return trimmed
    }

    /**
     * Merge semantics mirror the extension's `updateCollectionNeon` (and
     * `mergeCollectionUpdates`): a field the caller did not pass keeps the
     * current value — a rename never blanks the description or the colour
     * by accident.
     */
    fun mergeCollectionUpdates(current: Collection, updates: CollectionUpdates): Collection =
        current.copy(
            name = updates.name ?: current.name,
            description = updates.description ?: current.description,
            color = updates.color ?: current.color,
            imageCount = updates.imageCount ?: current.imageCount,
        )

    /**
     * An item moving between collections: which stored counts must change
     * (null = leave that count alone). The port of
     * `collectionCountDeltas` — the same rule the extension's detail
     * editor uses (GalleryPage.jsx:4099): the old collection loses one,
     * the new one gains one, and a move to the same collection — or to
     * "no collection" from "no collection" — changes nothing.
     *
     * Clamping to >= 0 is the caller's job: the SQL does it with
     * `greatest(0, ...)` (the web API shape; the extension clamps
     * client-side).
     */
    data class CountDeltas(val decrement: String?, val increment: String?)

    fun collectionCountDeltas(oldCollectionId: String?, newCollectionId: String?): CountDeltas {
        val old = oldCollectionId?.ifEmpty { null }
        val new = newCollectionId?.ifEmpty { null }
        val changed = old != new
        return CountDeltas(
            decrement = if (changed && old != null) old else null,
            increment = if (changed && new != null) new else null,
        )
    }

    /**
     * The count change of a trash move, in the same delta shape: soft
     * delete takes one off the item's collection, restore puts it back.
     * Vaulted items are excluded on both sides — they left their
     * collection count behind when they entered the vault (extension
     * `moveToTrashNeon` / `restoreFromTrashNeon`, storage.js:2611/2641).
     */
    fun trashCountDelta(collectionId: String?, wasVaultItem: Boolean): Int =
        if (collectionId.isNullOrEmpty() || wasVaultItem) 0 else -1

    fun restoreCountDelta(collectionId: String?, wasVaultItem: Boolean): Int =
        if (collectionId.isNullOrEmpty() || wasVaultItem) 0 else 1
}

/** one cover-thumb candidate row, newest first from the query */
data class CoverThumbRow(
    val collectionId: String,
    val thumbUrl: String,
)

/**
 * Group cover candidates into up to [limit] real thumbs per
 * collection (1.0.67 cards). Blank urls and repeats drop out; the
 * query's newest-first order is kept.
 */
fun coverThumbsOf(rows: List<CoverThumbRow>, limit: Int = 3): Map<String, List<String>> {
    val byCollection = linkedMapOf<String, MutableList<String>>()
    for (row in rows) {
        if (row.collectionId.isEmpty() || row.thumbUrl.isEmpty()) continue
        val list = byCollection.getOrPut(row.collectionId) { mutableListOf() }
        if (list.size < limit && row.thumbUrl !in list) list += row.thumbUrl
    }
    return byCollection
}

/** map a `public.collections` row (Neon: text values, column names) to a collection */
fun Map<String, JsonElement>.toCollection(): Collection =
    Collection(
        id = this["id"].asTextOrEmpty(),
        name = this["name"].asTextOrEmpty(),
        description = this["description"].asTextOrEmpty(),
        color = this["color"].asTextOrEmpty(),
        imageCount = (this["image_count"].asLongOrNull() ?: 0L).toInt(),
        createdAt = this["created_at"].asTextOrEmpty(),
        updatedAt = this["updated_at"].asTextOrEmpty(),
    )
