package com.imgvault.app.data.link

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.fakeHttpClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPreviewRefresherTest {

    private fun refresher(
        captured: MutableList<Request>,
        handler: (Request) -> Pair<Int, String>,
        updates: MutableList<Pair<String, String>> = mutableListOf(),
        gates: MutableList<Pair<String, Long>> = mutableListOf(),
    ): LinkPreviewRefresher = LinkPreviewRefresher(
        fakeHttpClient(captured, handler),
        onUpdate = { id, url -> updates.add(id to url) },
        onGate = { id, retryAt -> gates.add(id to retryAt) },
    )

    private fun pageWithOgImage(url: String): String =
        """<html><head><meta property="og:image" content="$url"></head><body>x</body></html>"""

    @Test
    fun `a fresh og image is stored`() = runBlocking {
        val captured = mutableListOf<Request>()
        val updates = mutableListOf<Pair<String, String>>()
        val gates = mutableListOf<Pair<String, Long>>()
        val refresher = refresher(
            captured,
            { 200 to pageWithOgImage("https://cdn.example/fresh.jpg") },
            updates,
            gates,
        )
        val item = MediaItem(
            id = "abc",
            linkUrl = "https://example.com/post",
            linkPreviewImageUrl = "https://old.example/dead.jpg",
        )
        val result = refresher.refresh(item, "https://old.example/dead.jpg")
        assertEquals(LinkPreviewRefreshResult.Updated("https://cdn.example/fresh.jpg"), result)
        assertEquals(listOf("abc" to "https://cdn.example/fresh.jpg"), updates)
        assertTrue(gates.isEmpty())
        assertEquals("https://example.com/post", captured.single().url.toString())
    }

    @Test
    fun `a page with no image gates the item for 7 days`() = runBlocking {
        val updates = mutableListOf<Pair<String, String>>()
        val gates = mutableListOf<Pair<String, Long>>()
        val before = System.currentTimeMillis()
        val refresher = refresher(
            mutableListOf(),
            { 200 to "<html><head><title>no image</title></head></html>" },
            updates,
            gates,
        )
        val item = MediaItem(id = "abc", linkUrl = "https://example.com/post")
        val result = refresher.refresh(item)
        val after = System.currentTimeMillis()
        assertTrue(result is LinkPreviewRefreshResult.Gated)
        assertEquals("no-image", (result as LinkPreviewRefreshResult.Gated).reason)
        assertTrue(updates.isEmpty())
        assertEquals(1, gates.size)
        assertTrue(gates[0].second in (before + LINK_PREVIEW_RETRY_MS)..(after + LINK_PREVIEW_RETRY_MS))
    }

    @Test
    fun `an extraction returning the dead url gates instead of re-storing it`() = runBlocking {
        val updates = mutableListOf<Pair<String, String>>()
        val gates = mutableListOf<Pair<String, Long>>()
        val refresher = refresher(
            mutableListOf(),
            { 200 to pageWithOgImage("https://old.example/dead.jpg") },
            updates,
            gates,
        )
        val item = MediaItem(
            id = "abc",
            linkUrl = "https://example.com/post",
            linkPreviewImageUrl = "https://old.example/dead.jpg",
        )
        val result = refresher.refresh(item, "https://old.example/dead.jpg")
        assertTrue(result is LinkPreviewRefreshResult.Gated)
        assertEquals("same-as-stored", (result as LinkPreviewRefreshResult.Gated).reason)
        assertTrue(updates.isEmpty())
        assertEquals(1, gates.size)
    }

    @Test
    fun `a page fetch failure throws and writes nothing`() {
        val updates = mutableListOf<Pair<String, String>>()
        val gates = mutableListOf<Pair<String, Long>>()
        val refresher = refresher(mutableListOf(), { 404 to "not found" }, updates, gates)
        val item = MediaItem(id = "abc", linkUrl = "https://example.com/post")
        assertThrows(LinkPreviewRefreshException::class.java) {
            runBlocking { refresher.refresh(item) }
        }
        assertTrue(updates.isEmpty())
        assertTrue(gates.isEmpty())
    }

    @Test
    fun `one refresh per item per session, the second is claimed`() = runBlocking {
        val captured = mutableListOf<Request>()
        val refresher = refresher(
            captured,
            { 200 to pageWithOgImage("https://cdn.example/fresh.jpg") },
        )
        val item = MediaItem(id = "abc", linkUrl = "https://example.com/post")
        assertEquals(
            LinkPreviewRefreshResult.Updated("https://cdn.example/fresh.jpg"),
            refresher.refresh(item),
        )
        assertEquals(LinkPreviewRefreshResult.AlreadyClaimed, refresher.refresh(item))
        assertEquals(1, captured.size)
    }

    @Test
    fun `a gated item is never fetched`() = runBlocking {
        val captured = mutableListOf<Request>()
        val refresher = refresher(
            captured,
            { 200 to pageWithOgImage("https://cdn.example/fresh.jpg") },
        )
        val extra = Json.parseToJsonElement(
            """{"linkPreviewRetryAt":${System.currentTimeMillis() + 100000}}""",
        ).jsonObject
        val item = MediaItem(id = "abc", linkUrl = "https://example.com/post", extra = extra)
        assertEquals(LinkPreviewRefreshResult.AlreadyGated, refresher.refresh(item))
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `an item with no link url throws without fetching`() {
        val captured = mutableListOf<Request>()
        val refresher = refresher(
            captured,
            { 200 to pageWithOgImage("https://cdn.example/fresh.jpg") },
        )
        assertThrows(LinkPreviewRefreshException::class.java) {
            runBlocking { refresher.refresh(MediaItem(id = "abc")) }
        }
        assertTrue(captured.isEmpty())
    }
}
