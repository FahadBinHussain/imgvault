package com.imgvault.app.data.collections

import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.ImgVaultException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient

/**
 * The collections table over Neon — list, create, rename, delete, and
 * assigning items to a collection.
 *
 * Same wire as the gallery: SQL-over-HTTP through [NeonClient], the
 * connection string from Settings, every value arriving as text.
 *
 * Rules (ported from the extension, `storage.js:3079-3175`, and the web
 * `/api/collections` route):
 * - a new collection gets id `collection_<ms>` and starts at 0 items
 * - a name is required and stored trimmed; a blank name throws before
 *   any write
 * - rename merges: fields the caller did not pass keep their value
 * - delete nulls `collection_id` on the members FIRST, then drops the
 *   row — the images stay in the gallery (the web route's order: if the
 *   delete failed after the nulling, the members are merely unassigned,
 *   never orphaned behind a deleted id)
 * - counts move only through item operations, clamped at zero with
 *   `greatest(0, ...)` — never by writing `image_count` directly from
 *   the UI
 */
class CollectionsRepository(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
) {
    private fun client(): NeonClient {
        val connectionString = settings.neonUrl
            ?: throw ImgVaultException(
                "No Neon database is configured yet. Add your Neon connection string in Settings.",
            )
        return NeonClient(connectionString, http)
    }

    /** all collections, A–Z by name — the extension's `getCollectionsNeon` order */
    suspend fun listCollections(): List<Collection> = withContext(Dispatchers.IO) {
        val rows = client().query(LIST_SQL)
        rows.map { it.toCollection() }
    }

    /**
     * Cover thumbnails per collection (1.0.67 cards): up to three
     * real item thumbs, newest first. One query for every
     * collection; the grouping is [coverThumbsOf] (pure, tested).
     * Vaulted rows are excluded — their plaintext columns are blank
     * and their previews are encrypted.
     */
    suspend fun coverThumbs(): Map<String, List<String>> = withContext(Dispatchers.IO) {
        val rows = client().query(COVER_SQL)
        coverThumbsOf(
            rows.map { row ->
                CoverThumbRow(
                    collectionId = row["collection_id"].asTextOrEmpty(),
                    thumbUrl = listOf(
                        row["imgbb_thumb_url"].asTextOrEmpty(),
                        row["link_preview_image_url"].asTextOrEmpty(),
                        row["imgbb_url"].asTextOrEmpty(),
                        row["pixvid_url"].asTextOrEmpty(),
                        row["source_image_url"].asTextOrEmpty(),
                    ).firstOrNull { it.startsWith("http") }.orEmpty(),
                )
            },
        )
    }

    /** one collection by id, or null when it does not exist */
    suspend fun loadCollection(id: String): Collection? = withContext(Dispatchers.IO) {
        val rows = client().query(LOAD_SQL, listOf(JsonPrimitive(id)))
        rows.firstOrNull()?.toCollection()
    }

    /**
     * Create a collection. The name is validated (and trimmed) before the
     * insert — a blank name throws [IllegalArgumentException] with the
     * extension's message instead of writing a nameless row.
     */
    suspend fun createCollection(
        name: String,
        description: String = "",
        color: String = "",
    ): Collection = withContext(Dispatchers.IO) {
        val cleanName = CollectionsLogic.normalizeCollectionName(name)
        val id = CollectionsLogic.createCollectionId()
        client().query(
            "insert into public.collections " +
                "(id, name, description, color, image_count, created_at, updated_at) " +
                "values (${'$'}1, ${'$'}2, ${'$'}3, ${'$'}4, 0, now(), now())",
            listOf(
                JsonPrimitive(id),
                JsonPrimitive(cleanName),
                JsonPrimitive(description.trim()),
                JsonPrimitive(color.trim()),
            ),
        )
        Collection(id = id, name = cleanName, description = description.trim(), color = color.trim())
    }

    /**
     * Rename a collection — the name is validated like a create, and the
     * description / colour the caller did not pass keep their current
     * values (the extension's `??` merge). Throws [ImgVaultException]
     * when the id does not exist.
     */
    suspend fun renameCollection(
        id: String,
        name: String,
        description: String? = null,
        color: String? = null,
    ): Collection = withContext(Dispatchers.IO) {
        val cleanName = CollectionsLogic.normalizeCollectionName(name)
        val current = loadCollection(id)
            ?: throw ImgVaultException("Collection not found — it may already be deleted.")
        val merged = CollectionsLogic.mergeCollectionUpdates(
            current,
            CollectionUpdates(
                name = cleanName,
                description = description,
                color = color,
            ),
        )
        client().query(
            "update public.collections set name = ${'$'}2, description = ${'$'}3, color = ${'$'}4, " +
                "updated_at = now() where id = ${'$'}1",
            listOf(
                JsonPrimitive(id),
                JsonPrimitive(merged.name),
                JsonPrimitive(merged.description),
                JsonPrimitive(merged.color),
            ),
        )
        merged
    }

    /**
     * Delete a collection. The members lose the assignment and stay in
     * the gallery — nothing is ever deleted with its collection. Returns
     * how many items were unassigned.
     */
    suspend fun deleteCollection(id: String): Int = withContext(Dispatchers.IO) {
        val members = client().query(
            "select id from public.media_items where collection_id = ${'$'}1",
            listOf(JsonPrimitive(id)),
        )
        client().query(
            DELETE_UNASSIGN_SQL,
            listOf(JsonPrimitive(id)),
        )
        client().query(
            "delete from public.collections where id = ${'$'}1",
            listOf(JsonPrimitive(id)),
        )
        members.size
    }

    /**
     * Move an item into a collection — or out of it when [collectionId]
     * is null (the extension detail editor's "No Collection" option).
     * The old collection loses one, the new one gains one, clamped at
     * zero; a move to the collection the item is already in is a no-op
     * and returns false, so a double-tap never moves the count twice.
     *
     * Throws [ImgVaultException] when the item does not exist, and when
     * it is in trash — a trashed item's collection count already dropped
     * on the soft delete, so assigning it there would double-count on
     * restore.
     */
    suspend fun assignToCollection(itemId: String, collectionId: String?): Boolean =
        withContext(Dispatchers.IO) {
            val rows = client().query(ITEM_COLLECTION_SQL, listOf(JsonPrimitive(itemId)))
            val row = rows.firstOrNull()
                ?: throw ImgVaultException("Item not found — it may already be deleted.")
            if (row["deleted_at"].asTextOrEmpty().isNotEmpty()) {
                throw ImgVaultException("That item is in trash — restore it before assigning it to a collection.")
            }
            val oldCollectionId = row["collection_id"].asTextOrEmpty().ifEmpty { null }
            val newCollectionId = collectionId?.ifEmpty { null }
            val deltas = CollectionsLogic.collectionCountDeltas(oldCollectionId, newCollectionId)
            if (deltas.decrement == null && deltas.increment == null) return@withContext false
            if (newCollectionId == null) {
                client().query(
                    "update public.media_items set collection_id = null, updated_at = now() where id = ${'$'}1",
                    listOf(JsonPrimitive(itemId)),
                )
            } else {
                client().query(
                    "update public.media_items set collection_id = ${'$'}2, updated_at = now() where id = ${'$'}1",
                    listOf(JsonPrimitive(itemId), JsonPrimitive(newCollectionId)),
                )
            }
            deltas.decrement?.let { adjustCollectionCount(it, -1) }
            deltas.increment?.let { adjustCollectionCount(it, 1) }
            true
        }

    /** collection counts move only through item operations, clamped at zero (web `images/route.js`) */
    private suspend fun adjustCollectionCount(collectionId: String, delta: Int) {
        client().query(
            ADJUST_COUNT_SQL,
            listOf(JsonPrimitive(collectionId), JsonPrimitive(delta)),
        )
    }

    companion object {
        val LIST_SQL = """
            select id, name, description, color, image_count, created_at, updated_at
            from public.collections
            order by name asc
        """.trimIndent()

        val COVER_SQL = """
            select collection_id, imgbb_thumb_url, link_preview_image_url,
              imgbb_url, pixvid_url, source_image_url
            from public.media_items
            where collection_id is not null
              and deleted_at is null
              and left(id, 9) <> '__imgvault_'
              and coalesce(lower(extra_metadata->>'isVaulted'), 'false') not in ('true', '1', 'yes')
            order by internal_added_timestamp desc, created_at desc
        """.trimIndent()

        val LOAD_SQL = """
            select id, name, description, color, image_count, created_at, updated_at
            from public.collections
            where id = ${'$'}1
            limit 1
        """.trimIndent()

        /** the two columns an assign needs: where the item is now, and whether it is trashed */
        val ITEM_COLLECTION_SQL = """
            select id, collection_id, deleted_at
            from public.media_items
            where id = ${'$'}1
            limit 1
        """.trimIndent()

        /**
         * Counts move only through item operations, and never below zero
         * — the `greatest(0, ...)` clamp is the web API's shape, not the
         * extension's unclamped increment (1.0.44).
         */
        val ADJUST_COUNT_SQL =
            "update public.collections set image_count = greatest(0, image_count + ${'$'}2), updated_at = now() where id = ${'$'}1"

        /**
         * Delete nulls the members — it never deletes them. The SQL
         * below is the whole guarantee: no `delete from
         * public.media_items` anywhere in this file.
         */
        val DELETE_UNASSIGN_SQL =
            "update public.media_items set collection_id = null, updated_at = now() where collection_id = ${'$'}1"
    }
}
