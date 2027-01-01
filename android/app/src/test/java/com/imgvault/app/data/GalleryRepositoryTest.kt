package com.imgvault.app.data

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the gallery insert shape (1.0.50) — the Neon call itself needs a
 * database, but the SQL + params are pure (`buildInsertUploadedItemQuery`),
 * so the metadata the worker now stores is pinned here: duration +
 * video dimensions, file_type_source, creation_date + its source.
 *
 * Param order follows the $ placeholders: 0 id, 1 kind, 2 is_video,
 * 3 title, 4 file_name, 5 file_size, 6 file_type, 7 now,
 * 8 extra_metadata, 9 sha256, 10 p_hash, 11 a_hash, 12 d_hash,
 * 13 width, 14 height, 15 source_image_url, 16 source_page_url,
 * 17 duration, 18 file_type_source, 19 creation_date,
 * 20 creation_date_source.
 */
class GalleryRepositoryTest {

    private fun build(
        durationSec: Double? = 83.5,
        width: Int = 1920,
        height: Int = 1080,
        fileTypeSource: String = "Share intent MIME type",
        creationDate: String? = "2026-12-01T10:00:00Z",
        creationDateSource: String = "OS lastModified",
    ) = GalleryRepository.buildInsertUploadedItemQuery(
        id = "android-share-q1",
        title = "clip",
        fileName = "clip.mp4",
        mimeType = "video/mp4",
        sizeBytes = 2048L,
        isVideo = true,
        width = width,
        height = height,
        sourcePageUrl = "https://www.instagram.com/reel/ABC123/",
        durationSec = durationSec,
        fileTypeSource = fileTypeSource,
        creationDate = creationDate,
        creationDateSource = creationDateSource,
        extra = "{}",
        now = "2026-12-04T10:00:00Z",
    )

    @Test
    fun `insert stores duration and video dimensions`() {
        val (sql, params) = build()
        assertTrue(sql.contains("duration"))
        assertEquals(JsonPrimitive(83.5), params[17])
        assertEquals(JsonPrimitive(1920), params[13])
        assertEquals(JsonPrimitive(1080), params[14])
    }

    @Test
    fun `insert stores file type and creation sources`() {
        val (sql, params) = build()
        assertTrue(sql.contains("file_type_source"))
        assertTrue(sql.contains("creation_date"))
        assertTrue(sql.contains("creation_date_source"))
        assertEquals(JsonPrimitive("Share intent MIME type"), params[18])
        assertEquals(JsonPrimitive("2026-12-01T10:00:00Z"), params[19])
        assertEquals(JsonPrimitive("OS lastModified"), params[20])
    }

    @Test
    fun `insert without a probe stores null duration`() {
        val (_, params) = build(durationSec = null, width = 0, height = 0)
        assertEquals(JsonNull, params[17])
        assertEquals(JsonNull, params[13])
        assertEquals(JsonNull, params[14])
    }

    @Test
    fun `insert without a file date falls back to the insert time and says so`() {
        // never faked: the date is now, and the source column names it
        // as the share/receive time instead of pretending it is the
        // file's own date.
        val (_, params) = build(creationDate = null, creationDateSource = "")
        assertEquals(JsonPrimitive("2026-12-04T10:00:00Z"), params[19])
        assertEquals(JsonPrimitive("Current timestamp (share/receive time)"), params[20])
    }

    @Test
    fun `insert with a file date but no source names os lastmodified`() {
        val (_, params) = build(creationDateSource = "")
        assertEquals(JsonPrimitive("2026-12-01T10:00:00Z"), params[19])
        assertEquals(JsonPrimitive("OS lastModified"), params[20])
    }

    @Test
    fun `insert upserts on conflict so a retry lands visible`() {
        // 1.0.101: DO NOTHING left the earlier attempt's row stale /
        // trashed / buried while the retry reported success. The
        // upsert updates in place, untrashes, bumps to the top, and
        // refuses a vaulted row; was_inserted tells the caller which
        // landing happened so the queue result can name the merge.
        val (sql, _) = build()
        assertTrue(sql.contains("on conflict (id) do update set"))
        assertTrue(sql.contains("deleted_at = null"))
        assertTrue(
            sql.contains(
                "internal_added_timestamp = excluded.internal_added_timestamp",
            ),
        )
        assertTrue(sql.contains("isVaulted"))
        assertTrue(sql.contains("returning id, (xmax = 0) as was_inserted"))
    }

    @Test
    fun `audio insert stores audio kind and mime file type`() {
        val (sql, params) = GalleryRepository.buildInsertUploadedItemQuery(
            id = "android-share-q2",
            title = "song",
            fileName = "song.mp3",
            mimeType = "audio/mpeg",
            sizeBytes = 4096L,
            isVideo = false,
            durationSec = 201.0,
            extra = "{\"source\":\"android-share\",\"isAudio\":true}",
            now = "2026-12-18T10:00:00Z",
            kind = "audio",
        )
        assertEquals(JsonPrimitive("audio"), params[1])
        assertEquals(JsonPrimitive(false), params[2])
        assertEquals(JsonPrimitive("audio/mpeg"), params[6])
        assertEquals(JsonPrimitive(201.0), params[17])
        assertTrue(sql.contains("spz_url"))
    }

    @Test
    fun `scene insert stores bundle columns`() {
        val (sql, params) = GalleryRepository.buildInsertUploadedItemQuery(
            id = "android-share-q3",
            title = "room",
            fileName = "room.spz",
            mimeType = "model/spz",
            sizeBytes = 8192L,
            isVideo = false,
            extra = "{}",
            now = "2026-12-18T10:00:00Z",
            kind = "scene",
            spzUrl = "https://cdn.example.com/room.spz",
            spzFileSize = 8192L,
            textureUrl = "https://cdn.example.com/room.webp",
            textureFileSize = 1024L,
            configJson = "{\"position\":[0,0,0]}",
        )
        assertEquals(JsonPrimitive("scene"), params[1])
        assertEquals(JsonPrimitive("model/spz"), params[6])
        assertEquals(JsonPrimitive("https://cdn.example.com/room.spz"), params[21])
        assertEquals(JsonPrimitive(8192L), params[22])
        assertEquals(JsonPrimitive("https://cdn.example.com/room.webp"), params[23])
        assertEquals(JsonPrimitive(1024L), params[24])
        assertEquals(JsonPrimitive("{\"position\":[0,0,0]}"), params[25])
        assertTrue(sql.contains("config_json"))
    }

    @Test
    fun `link insert stores the extension link row shape`() {
        val (sql, params) = GalleryRepository.buildInsertLinkItemQuery(
            id = "android-share-q4",
            linkUrl = "https://www.example.com/post/?utm_source=x",
            pageTitle = "A post",
            previewImageUrl = "https://example.com/og.jpg",
            faviconUrl = "https://www.example.com/favicon.ico",
            now = "2026-12-18T10:00:00Z",
        )
        assertTrue(sql.contains("'link', false, true"))
        assertTrue(sql.contains("on conflict (id) do nothing"))
        assertEquals(JsonPrimitive("android-share-q4"), params[0])
        assertEquals(JsonPrimitive("A post"), params[1])
        assertEquals(JsonPrimitive("https://www.example.com/post/?utm_source=x"), params[3])
        // canonical: tracking params stripped by the dup-check form
        assertEquals(JsonPrimitive("https://www.example.com/post"), params[4])
        assertEquals(JsonPrimitive("https://example.com/og.jpg"), params[5])
        assertEquals(JsonPrimitive("https://www.example.com/favicon.ico"), params[6])
    }

    @Test
    fun `image insert stores exif metadata column`() {
        val (sql, params) = GalleryRepository.buildInsertUploadedItemQuery(
            id = "android-share-q5",
            title = "photo",
            fileName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048L,
            isVideo = false,
            extra = "{}",
            now = "2026-12-18T10:00:00Z",
            exifJson = "{\"Make\":\"samsung\",\"ISO\":400}",
        )
        assertTrue(sql.contains("exif_metadata"))
        assertEquals(
            JsonPrimitive("{\"Make\":\"samsung\",\"ISO\":400}"),
            params[26],
        )
    }

    @Test
    fun `insert stores the picked collection and tags`() {
        // parity #8: the sheet's pick lands on the row; tags are
        // normalized like the detail editor (trim, no dupes), and
        // RETURNING id is what lets the caller count the collection
        // only when the row actually landed
        val (sql, params) = GalleryRepository.buildInsertUploadedItemQuery(
            id = "android-share-q7",
            title = "photo",
            fileName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048L,
            isVideo = false,
            extra = "{}",
            now = "2026-12-18T10:00:00Z",
            collectionId = "collection_123",
            tags = listOf(" cat ", "Cat", "dhaka", ""),
        )
        assertTrue(sql.contains("tags, collection_id"))
        assertTrue(sql.contains("returning id"))
        assertEquals(JsonPrimitive("[\"cat\",\"dhaka\"]"), params[27])
        assertEquals(JsonPrimitive("collection_123"), params[28])
    }

    @Test
    fun `insert without a pick stores empty tags and null collection`() {
        val (_, params) = build()
        assertEquals(JsonPrimitive("[]"), params[27])
        assertEquals(JsonNull, params[28])
    }

    @Test
    fun `link insert stores the picked collection and tags`() {
        val (sql, params) = GalleryRepository.buildInsertLinkItemQuery(
            id = "android-share-q8",
            linkUrl = "https://www.example.com/post",
            pageTitle = "A post",
            previewImageUrl = "",
            faviconUrl = "",
            now = "2026-12-18T10:00:00Z",
            collectionId = "collection_123",
            tags = listOf("read-later"),
        )
        assertTrue(sql.contains("collection_id"))
        assertTrue(sql.contains("returning id"))
        assertEquals(JsonPrimitive("[\"read-later\"]"), params[7])
        assertEquals(JsonPrimitive("collection_123"), params[8])
    }

    @Test
    fun `link insert without a pick stores empty tags and null collection`() {
        val (_, params) = GalleryRepository.buildInsertLinkItemQuery(
            id = "android-share-q9",
            linkUrl = "https://www.example.com/post",
            pageTitle = "A post",
            previewImageUrl = "",
            faviconUrl = "",
            now = "2026-12-18T10:00:00Z",
        )
        assertEquals(JsonPrimitive("[]"), params[7])
        assertEquals(JsonNull, params[8])
    }

    @Test
    fun `insert without exif stores null not empty object`() {
        val (_, params) = GalleryRepository.buildInsertUploadedItemQuery(
            id = "android-share-q6",
            title = "photo",
            fileName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048L,
            isVideo = false,
            extra = "{}",
            now = "2026-12-18T10:00:00Z",
        )
        assertEquals(kotlinx.serialization.json.JsonNull, params[26])
    }
}
