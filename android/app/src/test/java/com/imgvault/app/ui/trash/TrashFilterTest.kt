package com.imgvault.app.ui.trash

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.ui.trash.TrashFilter.matchesTrashQuery
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity #29: trash search + kind chips over trashed rows. */
class TrashFilterTest {

    private val items = listOf(
        MediaItem(id = "1", kind = "image", pageTitle = "Sunset photo", tags = listOf("field")),
        MediaItem(id = "2", kind = "video", isVideo = true, fileName = "reel.mp4"),
        MediaItem(id = "3", kind = "link", isLink = true, linkUrl = "https://example.com/story"),
        MediaItem(id = "4", kind = "audio", fileName = "song.mp3", fileType = "audio/mpeg"),
    )

    @Test
    fun `search matches title tags file and link`() {
        assertTrue(items[0].matchesTrashQuery("sunset"))
        assertTrue(items[0].matchesTrashQuery("field"))
        assertTrue(items[1].matchesTrashQuery("reel"))
        assertTrue(items[2].matchesTrashQuery("example.com"))
        assertFalse(items[0].matchesTrashQuery("reel"))
        assertTrue(items[0].matchesTrashQuery("  "))
    }

    @Test
    fun `kind filter and counts follow the searched set`() {
        assertEquals(listOf("2"), TrashFilter.apply(items, "", "video").map { it.id })
        assertEquals(listOf("4"), TrashFilter.apply(items, "", "audio").map { it.id })
        assertEquals(4, TrashFilter.apply(items, "", "all").size)
        val counts = TrashFilter.kindCounts(items, "s")
        assertEquals(counts["all"], TrashFilter.apply(items, "s", "all").size)
        assertEquals(1, TrashFilter.kindCounts(items, "")["link"])
    }

    @Test
    fun `selection prune drops hidden rows`() {
        assertEquals(
            setOf("2"),
            TrashFilter.pruneSelection(setOf("1", "2", "gone"), listOf(items[1])),
        )
    }

    @Test
    fun `terabox refresh predicate covers stored path only`() {
        assertFalse(TrashFilter.needsTeraBoxRefresh(items))
        assertTrue(
            TrashFilter.needsTeraBoxRefresh(
                listOf(
                    MediaItem(
                        id = "9",
                        extra = buildJsonObject {
                            put("teraboxPath", JsonPrimitive("/video.mp4"))
                        },
                    ),
                ),
            ),
        )
    }

    @Test
    fun `selection toggles`() {
        assertEquals(setOf("1"), TrashFilter.toggleSelection(emptySet(), "1"))
        assertEquals(emptySet<String>(), TrashFilter.toggleSelection(setOf("1"), "1"))
        assertEquals(setOf("1", "2"), TrashFilter.toggleSelection(setOf("1"), "2"))
    }
}
