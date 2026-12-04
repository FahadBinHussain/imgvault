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
    fun `insert keeps the on-conflict guard`() {
        val (sql, _) = build()
        assertTrue(sql.contains("on conflict (id) do nothing"))
    }
}
