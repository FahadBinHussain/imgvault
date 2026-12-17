package com.imgvault.app.data.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaItemSourcesTest {

    private fun itemWithExtra(extraJson: String): MediaItem {
        val extra: JsonObject = Json.parseToJsonElement(extraJson).jsonObject
        return MediaItem(id = "x", extra = extra)
    }

    // --- playable video sources -------------------------------------------------

    @Test
    fun `preferred host plays first`() {
        val item = itemWithExtra(
            """{"videoHosts":{
                "filemoon":{"url":"https://filemoon.example/watch","directUrl":"https://filemoon.example/f.mp4"},
                "terabox":{"directUrl":"https://dm-d.terabox.com/file/abc"}}}""",
        )
        val sources = item.videoSources("filemoon")
        assertEquals(listOf("filemoon", "terabox"), sources.map { it.sourceKey })
        assertEquals(item.displayVideo("filemoon")?.sourceKey, "filemoon")
    }

    @Test
    fun `a direct file link wins over a watch page even when the watch host is preferred`() {
        val item = itemWithExtra(
            """{"videoHosts":{
                "filemoon":{"url":"https://filemoon.example/watch"},
                "terabox":{"directUrl":"https://dm-d.terabox.com/file/abc"}}}""",
        )
        val sources = item.videoSources("filemoon")
        assertEquals(listOf("terabox", "filemoon"), sources.map { it.sourceKey })
        assertEquals("https://dm-d.terabox.com/file/abc", item.displayVideo("filemoon")?.url)
    }

    @Test
    fun `a telegram post page is skipped, the next host plays`() {
        val item = itemWithExtra(
            """{"videoHosts":{
                "telegram":{"directUrl":"https://t.me/somechannel/123"},
                "filemoon":{"url":"https://filemoon.example/watch","directUrl":"https://filemoon.example/f.mp4"}}}""",
        )
        val sources = item.videoSources("telegram")
        assertEquals(listOf("filemoon"), sources.map { it.sourceKey })
    }

    @Test
    fun `a telegram post page as the only link means no playable source`() {
        val item = itemWithExtra(
            """{"videoHosts":{"telegram":{"directUrl":"https://t.me/c/123456/789"}}}""",
        )
        assertTrue(item.videoSources("telegram").isEmpty())
        assertNull(item.displayVideo("telegram"))
    }

    @Test
    fun `no video hosts means no playable source`() {
        assertTrue(MediaItem(id = "x").videoSources("filemoon").isEmpty())
    }

    @Test
    fun `unknown preferred host still lists every host`() {
        val item = itemWithExtra(
            """{"videoHosts":{"udrop":{"url":"https://udrop.example/watch"}}}""",
        )
        assertEquals(listOf("udrop"), item.videoSources("notahost").map { it.sourceKey })
    }

    // --- link preview chain -----------------------------------------------------

    @Test
    fun `preview chain is linkPreviewImageUrl then previewImageUrl then ogImage then thumbnailUrl`() {
        val item = MediaItem(
            id = "x",
            linkPreviewImageUrl = "https://a.example/preview.jpg",
            extra = Json.parseToJsonElement(
                """{"previewImageUrl":"https://b.example/p.jpg","ogImage":"https://c.example/og.jpg","thumbnailUrl":"https://d.example/t.jpg"}""",
            ).jsonObject,
        )
        assertEquals("https://a.example/preview.jpg", item.linkPreviewImage())
        val noFirst = item.copy(linkPreviewImageUrl = "")
        assertEquals("https://b.example/p.jpg", noFirst.linkPreviewImage())
        val noSecond = noFirst.copy(extra = Json.parseToJsonElement(
            """{"ogImage":"https://c.example/og.jpg","thumbnailUrl":"https://d.example/t.jpg"}""",
        ).jsonObject)
        assertEquals("https://c.example/og.jpg", noSecond.linkPreviewImage())
        val lastOnly = noSecond.copy(extra = Json.parseToJsonElement(
            """{"thumbnailUrl":"https://d.example/t.jpg"}""",
        ).jsonObject)
        assertEquals("https://d.example/t.jpg", lastOnly.linkPreviewImage())
        assertEquals("", MediaItem(id = "x").linkPreviewImage())
    }

    @Test
    fun `the favicon is never the preview image`() {
        val item = MediaItem(
            id = "x",
            faviconUrl = "https://example.com/favicon.ico",
        )
        assertEquals("", item.linkPreviewImage())
    }

    @Test
    fun `link target is the saved url, canonical as fallback`() {
        assertEquals(
            "https://example.com/post",
            MediaItem(id = "x", linkUrl = "https://example.com/post", linkUrlCanonical = "https://example.com/post?x=1").linkTargetUrl,
        )
        assertEquals(
            "https://example.com/canonical",
            MediaItem(id = "x", linkUrlCanonical = "https://example.com/canonical").linkTargetUrl,
        )
        assertEquals("", MediaItem(id = "x").linkTargetUrl)
    }

    // --- tile image candidates (1.0.61) ----------------------------------------

    @Test
    fun `tile candidates walk thumbs then full images then source`() {
        val item = MediaItem(
            id = "x",
            imgbbUrl = "https://imgbb.example/full.jpg",
            imgbbThumbUrl = "https://imgbb.example/thumb.jpg",
            sourceImageUrl = "https://reddit.example/source.jpg",
            extra = Json.parseToJsonElement(
                """{"imageHosts":{"pixvid":{"url":"https://pixvid.example/full.jpg","thumbnailUrl":"https://pixvid.example/thumb.jpg"}}}""",
            ).jsonObject,
        )
        assertEquals(
            listOf(
                "https://imgbb.example/thumb.jpg",
                "https://pixvid.example/thumb.jpg",
                "https://imgbb.example/full.jpg",
                "https://pixvid.example/full.jpg",
                "https://reddit.example/source.jpg",
            ),
            item.tileImageCandidates("imgbb"),
        )
    }

    @Test
    fun `a source-only image still has a tile candidate`() {
        val item = MediaItem(id = "x", sourceImageUrl = "https://reddit.example/source.jpg")
        assertEquals(listOf("https://reddit.example/source.jpg"), item.tileImageCandidates("imgbb"))
        assertEquals("", item.thumbnail("imgbb"))
    }

    @Test
    fun `a terabox-only still image is a tile candidate but a video direct link is not`() {
        val extra = Json.parseToJsonElement(
            """{"videoHosts":{"terabox":{"directUrl":"https://dm-d.terabox.com/file/abc"}}}""",
        ).jsonObject
        val image = MediaItem(id = "x", extra = extra)
        assertEquals(listOf("https://dm-d.terabox.com/file/abc"), image.tileImageCandidates("imgbb"))
        val video = MediaItem(id = "x", isVideo = true, extra = extra)
        assertTrue(video.tileImageCandidates("imgbb").isEmpty())
    }

    @Test
    fun `a telegram post page is never a tile candidate`() {
        val item = MediaItem(
            id = "x",
            extra = Json.parseToJsonElement(
                """{"imageHosts":{"telegram":{"url":"https://t.me/c/123456/789"}}}""",
            ).jsonObject,
        )
        assertTrue(item.tileImageCandidates("telegram").isEmpty())
    }

    @Test
    fun `link preview candidates fall through to host and source images`() {
        val item = MediaItem(
            id = "x",
            isLink = true,
            linkPreviewImageUrl = "https://a.example/dead-preview.jpg",
            sourceImageUrl = "https://reddit.example/source.jpg",
        )
        assertEquals(
            listOf("https://a.example/dead-preview.jpg", "https://reddit.example/source.jpg"),
            item.linkPreviewCandidates("imgbb"),
        )
    }

    @Test
    fun `duplicate and non-http candidates are dropped`() {
        val item = MediaItem(
            id = "x",
            imgbbUrl = "https://imgbb.example/full.jpg",
            imgbbThumbUrl = "https://imgbb.example/full.jpg",
            sourceImageUrl = "data:image/png;base64,AAAA",
        )
        assertEquals(listOf("https://imgbb.example/full.jpg"), item.tileImageCandidates("imgbb"))
    }

    // --- host labels ------------------------------------------------------------

    @Test
    fun `host labels match the extension provider catalog`() {
        assertEquals("ImgBB", hostLabel("imgbb"))
        assertEquals("Pixvid", hostLabel("pixvid"))
        assertEquals("Filemoon", hostLabel("filemoon"))
        assertEquals("UDrop", hostLabel("udrop"))
        assertEquals("TeraBox", hostLabel("terabox"))
        assertEquals("Telegram", hostLabel("telegram"))
        assertEquals("ImgBB", hostLabel(" ImgBB "))
        assertEquals("somehost", hostLabel("somehost"))
        assertEquals("", hostLabel(""))
    }
}
