package com.imgvault.app.data.collections

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CollectionsLogicTest {

    // ------------------------------------------------------------------
    // id shape — `collection_<ms>`, the extension's createCollectionId
    // ------------------------------------------------------------------

    @Test
    fun `id is the prefix plus the creation time in millis`() {
        assertEquals("collection_1700000000000", CollectionsLogic.createCollectionId(1700000000000L))
    }

    @Test
    fun `id suffix is digits only`() {
        val id = CollectionsLogic.createCollectionId(1700000000000L)
        assertTrue(id.removePrefix(CollectionsLogic.ID_PREFIX).all { it.isDigit() })
    }

    @Test
    fun `two creations a millisecond apart get different ids`() {
        assertTrue(
            CollectionsLogic.createCollectionId(1700000000000L) !=
                CollectionsLogic.createCollectionId(1700000000001L),
        )
    }

    // ------------------------------------------------------------------
    // name validation — the extension's normalizeCollectionName
    // ------------------------------------------------------------------

    @Test
    fun `a plain name passes through`() {
        assertEquals("Favourites", CollectionsLogic.normalizeCollectionName("Favourites"))
    }

    @Test
    fun `a name is stored trimmed`() {
        assertEquals("Favourites", CollectionsLogic.normalizeCollectionName("  Favourites  "))
    }

    @Test
    fun `a blank name throws the extension message`() {
        try {
            CollectionsLogic.normalizeCollectionName("   ")
            fail("a blank name must throw")
        } catch (error: IllegalArgumentException) {
            assertEquals("Collection name is required", error.message)
        }
    }

    @Test
    fun `an empty name throws`() {
        try {
            CollectionsLogic.normalizeCollectionName("")
            fail("an empty name must throw")
        } catch (error: IllegalArgumentException) {
            assertEquals("Collection name is required", error.message)
        }
    }

    @Test
    fun `a missing name throws`() {
        try {
            CollectionsLogic.normalizeCollectionName(null)
            fail("a missing name must throw")
        } catch (error: IllegalArgumentException) {
            assertEquals("Collection name is required", error.message)
        }
    }

    // ------------------------------------------------------------------
    // rename merge — the extension's updateCollectionNeon `??` wins
    // ------------------------------------------------------------------

    @Test
    fun `a rename keeps the description and colour it was not given`() {
        val current = Collection(
            id = "collection_1",
            name = "Old",
            description = "kept",
            color = "#ff0000",
            imageCount = 3,
        )
        val merged = CollectionsLogic.mergeCollectionUpdates(
            current,
            CollectionUpdates(name = "New"),
        )
        assertEquals("New", merged.name)
        assertEquals("kept", merged.description)
        assertEquals("#ff0000", merged.color)
        assertEquals(3, merged.imageCount)
    }

    @Test
    fun `an explicit description replaces the old one`() {
        val current = Collection(id = "collection_1", name = "Old", description = "old")
        val merged = CollectionsLogic.mergeCollectionUpdates(
            current,
            CollectionUpdates(name = "New", description = "new"),
        )
        assertEquals("new", merged.description)
    }

    // ------------------------------------------------------------------
    // count deltas on move — collectionCountDeltas
    // ------------------------------------------------------------------

    @Test
    fun `assigning from no collection increments only the new one`() {
        val deltas = CollectionsLogic.collectionCountDeltas(null, "collection_b")
        assertNull(deltas.decrement)
        assertEquals("collection_b", deltas.increment)
    }

    @Test
    fun `removing from a collection decrements only the old one`() {
        val deltas = CollectionsLogic.collectionCountDeltas("collection_a", null)
        assertEquals("collection_a", deltas.decrement)
        assertNull(deltas.increment)
    }

    @Test
    fun `moving between collections decrements the old and increments the new`() {
        val deltas = CollectionsLogic.collectionCountDeltas("collection_a", "collection_b")
        assertEquals("collection_a", deltas.decrement)
        assertEquals("collection_b", deltas.increment)
    }

    @Test
    fun `assigning to the same collection changes no count`() {
        val deltas = CollectionsLogic.collectionCountDeltas("collection_a", "collection_a")
        assertNull(deltas.decrement)
        assertNull(deltas.increment)
    }

    @Test
    fun `no collection on either side changes no count`() {
        val deltas = CollectionsLogic.collectionCountDeltas(null, null)
        assertNull(deltas.decrement)
        assertNull(deltas.increment)
    }

    @Test
    fun `an empty id counts as no collection`() {
        val deltas = CollectionsLogic.collectionCountDeltas("", "collection_b")
        assertNull(deltas.decrement)
        assertEquals("collection_b", deltas.increment)
    }

    // ------------------------------------------------------------------
    // count deltas on trash / restore — the same +-1, vault excluded
    // ------------------------------------------------------------------

    @Test
    fun `trash takes one off the item's collection`() {
        assertEquals(-1, CollectionsLogic.trashCountDelta("collection_a", wasVaultItem = false))
    }

    @Test
    fun `trash of an unassigned item takes nothing`() {
        assertEquals(0, CollectionsLogic.trashCountDelta(null, wasVaultItem = false))
    }

    @Test
    fun `trash of a vault item takes nothing — it left the count when it was vaulted`() {
        assertEquals(0, CollectionsLogic.trashCountDelta("collection_a", wasVaultItem = true))
    }

    @Test
    fun `restore puts one back on the item's collection`() {
        assertEquals(1, CollectionsLogic.restoreCountDelta("collection_a", wasVaultItem = false))
    }

    @Test
    fun `restore of an unassigned item puts nothing back`() {
        assertEquals(0, CollectionsLogic.restoreCountDelta(null, wasVaultItem = false))
    }

    @Test
    fun `restore of a vault item puts nothing back — it is excluded from counts`() {
        assertEquals(0, CollectionsLogic.restoreCountDelta("collection_a", wasVaultItem = true))
    }

    // ------------------------------------------------------------------
    // the count SQL clamps at zero — the web shape, not the extension's
    // unclamped increment
    // ------------------------------------------------------------------

    @Test
    fun `the count update clamps at zero`() {
        assertTrue(CollectionsRepository.ADJUST_COUNT_SQL.contains("greatest(0, image_count +"))
    }

    // ------------------------------------------------------------------
    // delete nulls the members — the images stay in the gallery
    // ------------------------------------------------------------------

    @Test
    fun `delete unassigns the members instead of deleting them`() {
        val sql = CollectionsRepository.DELETE_UNASSIGN_SQL
        assertTrue(sql.contains("set collection_id = null"))
        assertFalse(sql.contains("delete from public.media_items"))
    }

    // ------------------------------------------------------------------
    // row mapping — Neon hands every value over as text
    // ------------------------------------------------------------------

    private fun row(json: String): Map<String, kotlinx.serialization.json.JsonElement> {
        val obj: JsonObject = Json.parseToJsonElement(json).jsonObject
        return obj.entries.associate { (key, value) -> key to value }
    }

    @Test
    fun `a collection row maps with its stored count`() {
        val collection = row(
            """{"id":"collection_1","name":"Favourites","description":"d","color":"#ff0000",
               "image_count":"3","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-02T00:00:00Z"}""",
        ).toCollection()
        assertEquals("collection_1", collection.id)
        assertEquals("Favourites", collection.name)
        assertEquals("d", collection.description)
        assertEquals("#ff0000", collection.color)
        assertEquals(3, collection.imageCount)
        assertEquals("2026-01-01T00:00:00Z", collection.createdAt)
    }

    @Test
    fun `a missing count reads as zero`() {
        val collection = row("""{"id":"collection_1","name":"Favourites"}""").toCollection()
        assertEquals(0, collection.imageCount)
        assertEquals("", collection.description)
        assertEquals("", collection.color)
    }

    @Test
    fun `cover thumbs group newest first, capped at three, blanks and repeats dropped`() {
        val rows = listOf(
            CoverThumbRow("c1", "https://x/1.jpg"),
            CoverThumbRow("c1", ""),
            CoverThumbRow("c1", "https://x/2.jpg"),
            CoverThumbRow("c1", "https://x/1.jpg"),
            CoverThumbRow("c1", "https://x/3.jpg"),
            CoverThumbRow("c1", "https://x/4.jpg"),
            CoverThumbRow("c2", "https://x/9.jpg"),
            CoverThumbRow("", "https://x/none.jpg"),
        )
        val covers = coverThumbsOf(rows)
        assertEquals(listOf("https://x/1.jpg", "https://x/2.jpg", "https://x/3.jpg"), covers["c1"])
        assertEquals(listOf("https://x/9.jpg"), covers["c2"])
        assertEquals(null, covers[""])
    }
}
