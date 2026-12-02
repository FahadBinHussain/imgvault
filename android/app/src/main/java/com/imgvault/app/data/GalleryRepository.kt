package com.imgvault.app.data

import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.toMediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient

/** something in the data layer failed — the message names what and why */
class ImgVaultException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The gallery feed.
 *
 * The rows come straight from `public.media_items` over Neon's SQL-over-HTTP
 * API (the same query the extension runs), and the search / sort / filter
 * happen on the phone so the feed is instant.
 */
class GalleryRepository(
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

    suspend fun loadGallery(): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = client().query(GALLERY_SQL)
        rows.map { it.toMediaItem() }
    }

    suspend fun loadItem(id: String): MediaItem? = withContext(Dispatchers.IO) {
        val rows = client().query(ITEM_SQL, listOf(JsonPrimitive(id)))
        rows.firstOrNull()?.toMediaItem()
    }

    /**
     * Every row the duplicate check compares against — the same query the
     * extension's `getAllImagesForDuplicateCheckNeon` runs: all rows,
     * including trash (`deleted_at` set, flagged on the item), newest
     * first. System rows are filtered out by the checker, vaulted rows
     * never count as duplicates.
     */
    suspend fun getAllForDuplicateCheck(): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = client().query(DUPLICATE_CHECK_SQL)
        rows.map { it.toMediaItem() }
    }

    /**
     * Save a row for a file the app just uploaded (share-intent flow), so
     * it appears in the gallery like any other item.
     *
     * The id is stable per queue item (`android-share-<queueId>`), and the
     * insert is `ON CONFLICT (id) DO NOTHING` — a retried worker (or a
     * second run after a crash) cannot double-insert the same upload.
     * TeraBox links live in `extra_metadata` (the same shape the gallery
     * reads: teraboxUrl / teraboxWatchUrl / teraboxDirectUrl), and a
     * Telegram upload keeps its durable Bot API file_id there too.
     */
    suspend fun insertUploadedItem(
        id: String,
        title: String,
        fileName: String,
        mimeType: String,
        sizeBytes: Long,
        isVideo: Boolean,
        teraboxPath: String = "",
        teraboxFsId: String = "",
        teraboxDirectUrl: String = "",
        teraboxWatchUrl: String = "",
        thumbUrl: String = "",
        telegramFileId: String = "",
        telegramMessageId: Long = 0L,
        sha256: String = "",
        pHash: String = "",
        aHash: String = "",
        dHash: String = "",
        width: Int = 0,
        height: Int = 0,
        sourceImageUrl: String = "",
        sourcePageUrl: String = "",
    ): Unit = withContext(Dispatchers.IO) {
        val now = java.time.Instant.now().toString()
        val kind = if (isVideo) "video" else "image"
        val fileType = fileName.substringAfterLast('.', "").ifBlank {
            mimeType.substringAfter('/', "").ifBlank { kind }
        }
        val extra = buildString {
            append("{")
            append("\"source\":\"android-share\"")
            if (teraboxPath.isNotEmpty()) append(",\"teraboxPath\":\"${teraboxPath.replace("\"", "")}\"")
            if (teraboxFsId.isNotEmpty()) append(",\"teraboxFsId\":\"$teraboxFsId\"")
            if (teraboxDirectUrl.isNotEmpty()) append(",\"teraboxDirectUrl\":\"${teraboxDirectUrl.replace("\"", "")}\"")
            if (teraboxWatchUrl.isNotEmpty()) append(",\"teraboxWatchUrl\":\"${teraboxWatchUrl.replace("\"", "")}\"")
            if (teraboxPath.isNotEmpty()) append(",\"teraboxUrl\":\"${teraboxWatchUrl.replace("\"", "")}\"")
            if (thumbUrl.isNotEmpty()) append(",\"thumbnailUrl\":\"${thumbUrl.replace("\"", "")}\"")
            if (telegramFileId.isNotEmpty()) append(",\"telegramFileId\":\"$telegramFileId\"")
            if (telegramMessageId != 0L) append(",\"telegramMessageId\":$telegramMessageId")
            // The grid only reads imageHosts / videoHosts for the picture
            // (MediaItem.displayImage / thumbnail). A top-level
            // teraboxDirectUrl is invisible to it — a video finds it via
            // videoHosts' top-level fallback, an image shows the broken
            // placeholder. So nest the host link where the grid looks.
            if (teraboxDirectUrl.isNotEmpty()) {
                val hostJson = "{\"url\":\"${teraboxWatchUrl.replace("\"", "")}\"," +
                    "\"directUrl\":\"${teraboxDirectUrl.replace("\"", "")}\"," +
                    "\"thumbnailUrl\":\"${thumbUrl.replace("\"", "")}\"}"
                if (isVideo) append(",\"videoHosts\":{\"terabox\":$hostJson}")
                else append(",\"imageHosts\":{\"terabox\":$hostJson}")
            }
            append("}")
        }
        val sql = """
            insert into public.media_items
              (id, kind, is_video, is_link, page_title, file_name, file_size,
               file_type, internal_added_timestamp, creation_date, extra_metadata,
               sha256, p_hash, a_hash, d_hash, width, height,
               source_image_url, source_page_url)
            values (${'$'}1, ${'$'}2, ${'$'}3, false, ${'$'}4, ${'$'}5, ${'$'}6,
                    ${'$'}7, ${'$'}8, ${'$'}8, ${'$'}9::jsonb,
                    ${'$'}10, ${'$'}11, ${'$'}12, ${'$'}13, ${'$'}14, ${'$'}15,
                    ${'$'}16, ${'$'}17)
            on conflict (id) do nothing
        """.trimIndent()
        client().query(
            sql,
            listOf(
                JsonPrimitive(id),
                JsonPrimitive(kind),
                JsonPrimitive(isVideo),
                JsonPrimitive(title),
                JsonPrimitive(fileName),
                JsonPrimitive(sizeBytes),
                JsonPrimitive(fileType),
                JsonPrimitive(now),
                JsonPrimitive(extra),
                JsonPrimitive(sha256),
                JsonPrimitive(pHash),
                JsonPrimitive(aHash),
                JsonPrimitive(dHash),
                if (width > 0) JsonPrimitive(width) else JsonNull,
                if (height > 0) JsonPrimitive(height) else JsonNull,
                JsonPrimitive(sourceImageUrl),
                JsonPrimitive(sourcePageUrl),
            ),
        )
    }

    companion object {
        /**
         * The gallery query — the same columns and the same order as the
         * extension's `getImagesNeon`.
         *
         * The filters are the ones the web gallery runs: a vaulted item lives
         * in the Secret Vault, not in the gallery, and the system rows (the
         * vault config item) are not media at all.
         */
        val GALLERY_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where deleted_at is null
              and left(id, 9) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
              and coalesce(lower(extra_metadata->>'isVaulted'), 'false') not in ('true', '1', 'yes')
            order by internal_added_timestamp desc, created_at desc
        """.trimIndent()

        /**
         * The duplicate-check fetch — the same columns the extension's
         * `getAllImagesForDuplicateCheckNeon` reads. No WHERE clause on
         * purpose: trashed rows count as duplicates too (the extension
         * checks active AND trash); the checker filters system/vaulted
         * rows out in code.
         */
        val DUPLICATE_CHECK_SQL = """
            select
              id, is_video, is_link, page_title, source_image_url, source_page_url,
              sha256, p_hash, a_hash, d_hash, width, height, file_type,
              file_name, file_size, deleted_at,
              internal_added_timestamp, extra_metadata
            from public.media_items
            order by internal_added_timestamp desc
        """.trimIndent()

        val ITEM_SQL = """
            select
              id, kind, is_video, is_link, page_title, description, tags, collection_id,
              internal_added_timestamp, source_image_url, source_page_url, file_name, file_size,
              width, height, duration, file_type, file_type_source, creation_date, creation_date_source,
              sha256, p_hash, a_hash, d_hash,
              pixvid_url, pixvid_delete_url, imgbb_url, imgbb_delete_url, imgbb_thumb_url,
              filemoon_watch_url, filemoon_direct_url, udrop_watch_url, udrop_direct_url,
              link_url, link_url_canonical, link_preview_image_url, favicon_url, last_visited_at,
              spz_url, spz_file_size, texture_url, texture_file_size, config_json,
              deleted_at, created_at, updated_at, extra_metadata
            from public.media_items
            where id = ${'$'}1 and deleted_at is null
              and left(id, 9) <> '__imgvault_'
              and coalesce(extra_metadata->>'systemType', '') <> 'secretVaultConfig'
              and coalesce(lower(extra_metadata->>'isVaulted'), 'false') not in ('true', '1', 'yes')
            limit 1
        """.trimIndent()
    }
}
