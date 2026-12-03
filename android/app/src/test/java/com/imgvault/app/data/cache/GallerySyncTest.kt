package com.imgvault.app.data.cache

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sync delta is pure — pinned here without a database, so a change in
 * the diff rules fails the build instead of silently re-uploading the
 * whole feed into the cache on every resume.
 */
class GallerySyncTest {

    private fun item(id: String, title: String = id): MediaItem =
        MediaItem(id = id, pageTitle = title, fileName = "$id.jpg")

    private fun hashes(vararg items: MediaItem): Map<String, String> =
        items.associate { it.id to contentHashOf(it) }

    @Test
    fun `empty cache inserts everything`() {
        val fresh = listOf(item("a"), item("b"))
        val diff = diffGallery(emptyMap(), fresh)
        assertEquals(listOf("a", "b"), diff.inserted.map { it.id })
        assertTrue(diff.updated.isEmpty())
        assertTrue(diff.deleteIds.isEmpty())
    }

    @Test
    fun `unchanged rows produce no delta`() {
        val cached = listOf(item("a"), item("b"))
        val diff = diffGallery(hashes(*cached.toTypedArray()), cached)
        assertTrue(diff.isEmpty)
    }

    @Test
    fun `new changed and gone rows split correctly`() {
        val a = item("a")
        val bOld = item("b", "before")
        val c = item("c")
        val bNew = item("b", "after")
        val d = item("d")
        val diff = diffGallery(hashes(a, bOld, c), listOf(a, bNew, d))
        assertEquals(listOf("d"), diff.inserted.map { it.id })
        assertEquals(listOf("b"), diff.updated.map { it.id })
        assertEquals(listOf("c"), diff.deleteIds)
    }

    @Test
    fun `empty fetch deletes everything cached`() {
        val diff = diffGallery(hashes(item("a"), item("b")), emptyList())
        assertTrue(diff.inserted.isEmpty())
        assertTrue(diff.updated.isEmpty())
        assertEquals(listOf("a", "b"), diff.deleteIds.sorted())
    }

    @Test
    fun `a changed extra json counts as updated`() {
        val before = item("a").copy(
            extra = buildJsonObject { put("teraboxFsId", JsonPrimitive("111")) },
        )
        val after = item("a").copy(
            extra = buildJsonObject { put("teraboxFsId", JsonPrimitive("222")) },
        )
        val diff = diffGallery(hashes(before), listOf(after))
        assertEquals(listOf("a"), diff.updated.map { it.id })
        assertTrue(diff.inserted.isEmpty())
        assertTrue(diff.deleteIds.isEmpty())
    }

    @Test
    fun `mapper round-trips a full row`() {
        val original = MediaItem(
            id = "row-1",
            kind = "video",
            isVideo = true,
            pageTitle = "test video",
            description = "a description",
            tags = listOf("one", "two"),
            collectionId = "coll-9",
            internalAddedTimestamp = "2026-12-03T10:00:00Z",
            sourceImageUrl = "https://example.invalid/thumb.jpg",
            sourcePageUrl = "https://example.invalid/page",
            fileName = "test.mp4",
            fileSize = 123456L,
            width = 1920,
            height = 1080,
            duration = "83",
            fileType = "mp4",
            creationDate = "2026-12-01T00:00:00Z",
            sha256 = "abcdef",
            pHash = "p",
            aHash = "a",
            dHash = "d",
            imgbbUrl = "https://example.invalid/img.jpg",
            extra = JsonObject(
                mapOf(
                    "teraboxFsId" to JsonPrimitive("162703816961826"),
                    "teraboxPath" to JsonPrimitive("/test.mp4"),
                ),
            ),
        )
        val restored = original.toCacheEntity().toMediaItem()
        assertEquals(original, restored)
        assertEquals("162703816961826", restored.teraboxFsId)
    }
}
