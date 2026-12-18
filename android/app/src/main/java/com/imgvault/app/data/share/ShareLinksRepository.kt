package com.imgvault.app.data.share

import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.collections.CollectionsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient

/**
 * Public share links over the same Neon table the web app uses.
 *
 * Android has no NextAuth session, but it already holds the user's
 * Neon connection string. Mint/list/revoke therefore write the
 * exact `public.share_links` shape web writes; the public viewer
 * stays on web. The one web-only value is `user_id`, resolved as
 * the sole `public.users` row and refused loudly when ambiguous.
 */
class ShareLinksRepository(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
    private val galleryRepository: GalleryRepository,
    private val collectionsRepository: CollectionsRepository,
) {
    private fun client(): NeonClient {
        val connectionString = settings.neonUrl
            ?: throw ImgVaultException(
                "No Neon database is configured yet. Add your Neon connection string in Settings.",
            )
        return NeonClient(connectionString, http)
    }

    private suspend fun ownerId(): String {
        val rows = client().query(OWNER_SQL)
        return resolveShareOwnerId(rows.map { it["id"].asTextOrEmpty() })
    }

    suspend fun createItemLink(itemId: String): CreatedShareLink = withContext(Dispatchers.IO) {
        val item = galleryRepository.loadItem(itemId)
            ?: throw ImgVaultException("That item is not in the gallery any more — no share link was created.")
        val payload = shareItemPayload(item)
        upsert(
            shareKey = shareKey(ShareScope.ITEM, itemId = item.id),
            payload = payload,
            title = sharePayloadTitle(payload),
        )
    }

    suspend fun createCollectionLink(
        collectionId: String,
        collectionName: String? = null,
        filter: String = "all",
    ): CreatedShareLink = withContext(Dispatchers.IO) {
        val cleanFilter = requireShareFilter(filter)
        val collection = collectionsRepository.loadCollection(collectionId)
            ?: throw ImgVaultException("That collection no longer exists — no share link was created.")
        val items = galleryRepository.loadGallery()
            .filter { it.collectionId == collectionId }
        val payload = shareAlbumPayload(
            scope = ShareScope.COLLECTION,
            filter = cleanFilter,
            collectionId = collectionId,
            collectionName = collectionName ?: collection.name,
            items = items,
        )
        upsert(
            shareKey = shareKey(
                ShareScope.COLLECTION,
                collectionId = collectionId,
                filter = cleanFilter,
            ),
            payload = payload,
            title = sharePayloadTitle(payload),
        )
    }

    suspend fun createFilterLink(filter: String): CreatedShareLink = withContext(Dispatchers.IO) {
        val cleanFilter = requireShareFilter(filter)
        val payload = shareAlbumPayload(
            scope = ShareScope.FILTER,
            filter = cleanFilter,
            collectionId = null,
            collectionName = null,
            items = galleryRepository.loadGallery(),
        )
        upsert(
            shareKey = shareKey(ShareScope.FILTER, filter = cleanFilter),
            payload = payload,
            title = sharePayloadTitle(payload),
        )
    }

    private suspend fun upsert(
        shareKey: String,
        payload: JsonObject,
        title: String,
    ): CreatedShareLink {
        val owner = ownerId()
        val existing = client().query(
            FIND_LIVE_SQL,
            listOf(JsonPrimitive(owner), JsonPrimitive(shareKey)),
        ).firstOrNull()
        if (existing != null) {
            val id = existing["id"].asTextOrEmpty()
            val token = existing["token"].asTextOrEmpty()
            if (id.isBlank() || token.isBlank()) {
                throw ImgVaultException("The existing share link row is unreadable — nothing was published.")
            }
            client().query(
                REFRESH_SQL,
                listOf(JsonPrimitive(id), JsonPrimitive(payload.toString())),
            )
            return CreatedShareLink(
                token = token,
                url = publicShareUrl(token),
                title = title,
                refreshedExisting = true,
            )
        }

        var lastError: Exception? = null
        repeat(2) {
            val token = newShareToken()
            try {
                client().query(
                    INSERT_SQL,
                    listOf(
                        JsonPrimitive(owner),
                        JsonPrimitive(shareKey),
                        JsonPrimitive(token),
                        JsonPrimitive(payload.toString()),
                    ),
                )
                return CreatedShareLink(
                    token = token,
                    url = publicShareUrl(token),
                    title = title,
                    refreshedExisting = false,
                )
            } catch (error: Exception) {
                lastError = error
                val message = error.message.orEmpty().lowercase()
                val tokenCollision = "share_links_token" in message ||
                    ("duplicate key" in message && "token" in message)
                if (!tokenCollision) throw error
            }
        }
        throw ImgVaultException(
            "The share link could not be created after a token collision retry: " +
                (lastError?.message ?: "unknown error"),
            lastError,
        )
    }

    suspend fun listLinks(): List<ShareLinkRecord> = withContext(Dispatchers.IO) {
        val owner = ownerId()
        client().query(LIST_SQL, listOf(JsonPrimitive(owner))).map { row ->
            val token = row["token"].asTextOrEmpty()
            ShareLinkRecord(
                id = row["id"].asTextOrEmpty(),
                imageId = row["image_id"].asTextOrEmpty(),
                token = token,
                url = publicShareUrl(token),
                payload = row["image_data"].asJsonObjectOrEmpty(),
                createdAt = row["created_at"].asTextOrEmpty(),
                updatedAt = row["updated_at"].asTextOrEmpty(),
            )
        }
    }

    suspend fun revokeLink(id: String) = withContext(Dispatchers.IO) {
        val owner = ownerId()
        val rows = client().query(
            REVOKE_SQL,
            listOf(JsonPrimitive(owner), JsonPrimitive(id)),
        )
        if (rows.isEmpty()) {
            throw ImgVaultException("That share link was not found for this web user — it may already be revoked.")
        }
    }

    /**
     * Vault move-in revocation. Web only revokes the item-scope row;
     * Android also revokes album/filter snapshots containing the
     * item, because those frozen payloads would otherwise keep
     * serving plaintext URLs after the item entered the vault.
     */
    suspend fun revokeLinksContainingItem(itemId: String) = withContext(Dispatchers.IO) {
        client().query(REVOKE_ITEM_SQL, listOf(JsonPrimitive(itemId)))
        Unit
    }

    companion object {
        val OWNER_SQL = "select id from public.users order by created_at asc"
        val FIND_LIVE_SQL =
            "select id, token from public.share_links " +
                "where user_id = ${'$'}1::uuid and image_id = ${'$'}2 and revoked_at is null " +
                "order by updated_at desc limit 1"
        val REFRESH_SQL =
            "update public.share_links set image_data = ${'$'}2::json, updated_at = now() " +
                "where id = ${'$'}1::uuid"
        val INSERT_SQL =
            "insert into public.share_links (user_id, image_id, token, image_data) " +
                "values (${'$'}1::uuid, ${'$'}2, ${'$'}3, ${'$'}4::json)"
        val LIST_SQL =
            "select id, image_id, token, image_data, created_at, updated_at " +
                "from public.share_links " +
                "where user_id = ${'$'}1::uuid and revoked_at is null " +
                "order by updated_at desc"
        val REVOKE_SQL =
            "update public.share_links set revoked_at = now(), updated_at = now() " +
                "where user_id = ${'$'}1::uuid and id = ${'$'}2::uuid and revoked_at is null " +
                "returning id"
        val REVOKE_ITEM_SQL =
            "update public.share_links set revoked_at = now(), updated_at = now() " +
                "where revoked_at is null and (" +
                "image_id = ${'$'}1 or " +
                "image_data::jsonb @> jsonb_build_object(" +
                "'items', jsonb_build_array(jsonb_build_object('id', ${'$'}1::text))" +
                "))"
    }
}
