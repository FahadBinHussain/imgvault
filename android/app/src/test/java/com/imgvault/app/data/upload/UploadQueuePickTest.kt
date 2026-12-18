package com.imgvault.app.data.upload

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the sheet's collection/tag pick on the queue row (parity #8):
 * it survives the DataStore JSON round-trip (worker + retry read it
 * back), and a row stored by an older build — no pick fields at
 * all — still decodes with no pick, never a crash or a fake one.
 */
class UploadQueuePickTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `collection and tag pick survives the queue round trip`() {
        val row = QueuedUpload(
            id = "q1",
            fileName = "photo.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 2048,
            sourceApp = "Files",
            localFileName = "photo.jpg",
            collectionId = "collection_123",
            collectionName = "Cats",
            tags = listOf("cat", "dhaka"),
        )
        val decoded = json.decodeFromString<List<QueuedUpload>>(
            json.encodeToString(listOf(row)),
        ).single()
        assertEquals("collection_123", decoded.collectionId)
        assertEquals("Cats", decoded.collectionName)
        assertEquals(listOf("cat", "dhaka"), decoded.tags)
    }

    @Test
    fun `a row stored before the pick existed decodes with no pick`() {
        val oldJson = """
            [{"id":"q2","fileName":"clip.mp4","mimeType":"video/mp4",
              "sizeBytes":1024,"sourceApp":"Files","localFileName":"clip.mp4"}]
        """.trimIndent()
        val decoded = json.decodeFromString<List<QueuedUpload>>(oldJson).single()
        assertEquals("", decoded.collectionId)
        assertEquals("", decoded.collectionName)
        assertEquals(emptyList<String>(), decoded.tags)
    }
}
