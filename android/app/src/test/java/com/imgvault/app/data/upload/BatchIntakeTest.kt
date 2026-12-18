package com.imgvault.app.data.upload

import com.imgvault.app.ui.upload.BatchDestinationItem
import com.imgvault.app.ui.upload.destinationsForBatch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity #5/#6/#7 intake: picker batch kind handling, the scene
 * bundle subset rule, and the queue row's multi-host fields.
 */
class BatchIntakeTest {

    private fun batchOptions(items: List<BatchDestinationItem>) = destinationsForBatch(
        items = items,
        hasPixvidKey = true,
        hasImgbbKey = true,
        hasFilemoonKey = true,
        hasUdropKeys = true,
        hasTelegramToken = true,
    ).associateBy { it.destination }

    @Test
    fun `mixed batch shows per-host eligible counts`() {
        val options = batchOptions(
            listOf(
                BatchDestinationItem(false, true, 1000, "a.jpg", "image/jpeg"),
                BatchDestinationItem(false, true, 1000, "b.png", "image/png"),
                BatchDestinationItem(true, false, 1000, "c.mp4", "video/mp4"),
                BatchDestinationItem(false, false, 1000, "d.mp3", "audio/mpeg"),
                BatchDestinationItem(false, false, 1000, "e.spz", "model/spz"),
            ),
        )
        val imgbb = options.getValue(UploadDestination.IMGBB)
        assertTrue(imgbb.enabled)
        assertEquals(2, imgbb.eligibleCount)
        assertEquals(5, imgbb.totalCount)
        assertTrue(imgbb.capabilityLine.contains("2 of 5 files"))

        val filemoon = options.getValue(UploadDestination.FILEMOON)
        assertTrue(filemoon.enabled)
        assertEquals(1, filemoon.eligibleCount)

        val udrop = options.getValue(UploadDestination.UDROP)
        assertTrue(udrop.enabled)
        assertEquals(3, udrop.eligibleCount)

        val terabox = options.getValue(UploadDestination.TERABOX)
        assertTrue(terabox.enabled)
        assertEquals(5, terabox.eligibleCount)
        assertFalse(terabox.capabilityLine.contains("of 5 files"))
    }

    @Test
    fun `host eligible for no batch file is greyed with reasons`() {
        val options = batchOptions(
            listOf(
                BatchDestinationItem(true, false, 1000, "c.mp4", "video/mp4"),
                BatchDestinationItem(false, false, 1000, "d.mp3", "audio/mpeg"),
            ),
        )
        val imgbb = options.getValue(UploadDestination.IMGBB)
        assertFalse(imgbb.enabled)
        assertEquals(0, imgbb.eligibleCount)
        assertTrue(imgbb.disabledReason.orEmpty().contains("can't take"))
    }

    @Test
    fun `scene bundle subset is found inside a larger selection`() {
        val selection = classifySceneBundleSelection(
            listOf("photo.jpg", "room.spz", "clip.mp4", "texture.webp", "config.json"),
        )
        assertEquals(1, selection?.spzIndex)
        assertEquals(3, selection?.textureIndex)
        assertEquals(4, selection?.configIndex)
        assertEquals(setOf(1, 3, 4), selection?.indexes)
    }

    @Test
    fun `ambiguous scene selections are never guessed into a bundle`() {
        // two scenes
        assertNull(classifySceneBundleSelection(listOf("a.spz", "b.spz", "t.webp")))
        // two candidate textures
        assertNull(classifySceneBundleSelection(listOf("a.spz", "t1.webp", "t2.webp")))
        // two candidate configs
        assertNull(classifySceneBundleSelection(listOf("a.spz", "c1.json", "c2.json")))
        // lone spz is just a scene file
        assertNull(classifySceneBundleSelection(listOf("a.spz", "photo.jpg")))
        // no spz at all
        assertNull(classifySceneBundleSelection(listOf("t.webp", "c.json")))
    }

    @Test
    fun `multi-host queue fields survive the json round trip`() {
        val json = Json { ignoreUnknownKeys = true }
        val row = QueuedUpload(
            id = "q1",
            fileName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048,
            sourceApp = "File picker",
            localFileName = "photo.jpg",
            destination = UploadDestination.TERABOX,
            destinations = listOf(
                UploadDestination.TERABOX,
                UploadDestination.IMGBB,
                UploadDestination.TELEGRAM,
            ),
            batchId = "batch-1",
            warning = "Saved to TeraBox · missing ImgBB: bad key",
        )
        val decoded = json.decodeFromString<List<QueuedUpload>>(
            json.encodeToString(listOf(row)),
        ).single()
        assertEquals(row.destinations, decoded.destinations)
        assertEquals(row.destinations, decoded.effectiveDestinations)
        assertEquals("batch-1", decoded.batchId)
        assertTrue(decoded.warning.contains("missing ImgBB"))
    }

    @Test
    fun `a pre-multi-host row decodes and reads its single destination`() {
        val json = Json { ignoreUnknownKeys = true }
        val oldJson = """
            [{"id":"q2","fileName":"clip.mp4","mimeType":"video/mp4",
              "sizeBytes":1024,"sourceApp":"Files","localFileName":"clip.mp4",
              "destination":"UDROP"}]
        """.trimIndent()
        val decoded = json.decodeFromString<List<QueuedUpload>>(oldJson).single()
        assertEquals(emptyList<UploadDestination>(), decoded.destinations)
        assertEquals(listOf(UploadDestination.UDROP), decoded.effectiveDestinations)
        assertEquals("", decoded.batchId)
        assertEquals("", decoded.warning)
    }
}
