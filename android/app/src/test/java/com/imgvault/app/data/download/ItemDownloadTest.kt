package com.imgvault.app.data.download

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemDownloadTest {

    private fun itemWithExtra(extraJson: String): MediaItem {
        val extra = Json.parseToJsonElement(extraJson).jsonObject
        return MediaItem(id = "x", extra = extra)
    }

    // --- content-type validation (downloads.js port) -----------------------------

    @Test
    fun `html content type is html whatever the case or charset`() {
        assertTrue(isHtmlContentType("text/html"))
        assertTrue(isHtmlContentType("TEXT/HTML; charset=utf-8"))
        assertTrue(isHtmlContentType("text/html; charset=UTF-8"))
    }

    @Test
    fun `media content types are not html`() {
        assertTrue(!isHtmlContentType("video/mp4"))
        assertTrue(!isHtmlContentType("image/jpeg"))
        assertTrue(!isHtmlContentType("application/octet-stream"))
        assertTrue(!isHtmlContentType(""))
    }

    @Test
    fun `an html response throws before any byte is written`() {
        val error = assertThrows(DownloadValidationException::class.java) {
            requireDownloadableContentType("text/html; charset=utf-8", "filemoon")
        }
        assertTrue(error.message!!.contains("HTML download page"))
        assertTrue(error.message!!.contains("Filemoon"))
    }

    @Test
    fun `a non-html response passes the content-type check`() {
        requireDownloadableContentType("video/mp4", "filemoon")
        requireDownloadableContentType("", "terabox")
    }

    @Test
    fun `an empty response throws after the stream`() {
        val error = assertThrows(DownloadValidationException::class.java) {
            requireDownloadedBytes(0L, "imgbb")
        }
        assertTrue(error.message!!.contains("empty response"))
        requireDownloadedBytes(1L, "imgbb")
    }

    // --- download URL resolution --------------------------------------------------

    @Test
    fun `image download takes url then displayUrl then directUrl`() {
        val item = itemWithExtra(
            """{"imageHosts":{"imgbb":{"url":"https://i.ibb.co/a.jpg","displayUrl":"https://i.ibb.co/b.jpg","directUrl":"https://i.ibb.co/c.jpg"}}}""",
        )
        assertEquals("https://i.ibb.co/a.jpg", resolveDownloadUrl(item, "imgbb", false))
        val displayOnly = itemWithExtra("""{"imageHosts":{"imgbb":{"displayUrl":"https://i.ibb.co/b.jpg"}}}""")
        assertEquals("https://i.ibb.co/b.jpg", resolveDownloadUrl(displayOnly, "imgbb", false))
        val directOnly = itemWithExtra("""{"imageHosts":{"imgbb":{"directUrl":"https://i.ibb.co/c.jpg"}}}""")
        assertEquals("https://i.ibb.co/c.jpg", resolveDownloadUrl(directOnly, "imgbb", false))
    }

    @Test
    fun `video download takes the direct file link first`() {
        val item = itemWithExtra(
            """{"videoHosts":{"filemoon":{"url":"https://filemoon.example/watch","directUrl":"https://filemoon.example/f.mp4"}}}""",
        )
        assertEquals("https://filemoon.example/f.mp4", resolveDownloadUrl(item, "filemoon", true))
        val watchOnly = itemWithExtra("""{"videoHosts":{"filemoon":{"url":"https://filemoon.example/watch"}}}""")
        assertEquals("https://filemoon.example/watch", resolveDownloadUrl(watchOnly, "filemoon", true))
    }

    @Test
    fun `video download skips a telegram post page`() {
        val item = itemWithExtra(
            """{"videoHosts":{"telegram":{"directUrl":"https://t.me/somechannel/123","url":"https://t.me/somechannel/123"}}}""",
        )
        assertEquals("", resolveDownloadUrl(item, "telegram", true))
    }

    @Test
    fun `a host with nothing returns an empty download url`() {
        assertEquals("", resolveDownloadUrl(MediaItem(id = "x"), "imgbb", false))
        assertEquals("", resolveDownloadUrl(MediaItem(id = "x"), "filemoon", true))
    }

    // --- filename (getDownloadFileName port) ---------------------------------------

    @Test
    fun `a title that already carries an extension keeps it`() {
        val item = MediaItem(id = "x", pageTitle = "clip.mp4", kind = "video", isVideo = true)
        assertEquals("clip.mp4", downloadFileName(item, "https://cdn.example/file?sign=abc", "video/webm"))
    }

    @Test
    fun `the url extension wins over the content type`() {
        val item = MediaItem(id = "x", pageTitle = "photo", kind = "image")
        assertEquals("photo.jpg", downloadFileName(item, "https://i.ibb.co/x.jpg", "image/png"))
    }

    @Test
    fun `a signed cdn url with no extension falls through to the content type`() {
        val item = MediaItem(id = "x", pageTitle = "photo", kind = "image")
        assertEquals("photo.png", downloadFileName(item, "https://cdn.example/file?sign=abc", "image/png"))
    }

    @Test
    fun `no url and no content type falls through to the kind default`() {
        val image = MediaItem(id = "x", pageTitle = "photo", kind = "image")
        assertEquals("photo.jpg", downloadFileName(image))
        val video = MediaItem(id = "x", pageTitle = "vid", kind = "video", isVideo = true)
        assertEquals("vid.mp4", downloadFileName(video))
    }

    @Test
    fun `an unknown content type falls through to the kind default`() {
        val item = MediaItem(id = "x", pageTitle = "photo", kind = "image")
        assertEquals("photo.jpg", downloadFileName(item, "", "application/octet-stream"))
    }

    @Test
    fun `a forbidden character in the title becomes a dash`() {
        val item = MediaItem(id = "x", pageTitle = "a/b:c?d*e", kind = "image")
        assertEquals("a-b-c-d-e.jpg", downloadFileName(item))
    }

    @Test
    fun `an empty title becomes untitled`() {
        val item = MediaItem(id = "x", kind = "image")
        assertEquals("untitled.jpg", downloadFileName(item))
    }

    @Test
    fun `a long title is cut to 120 characters before the extension`() {
        val item = MediaItem(id = "x", pageTitle = "a".repeat(200), kind = "image")
        val name = downloadFileName(item)
        assertEquals("a".repeat(120) + ".jpg", name)
    }

    // --- bulk target pick (parity #16) -------------------------------------------

    @Test
    fun `bulk download prefers the preferred host and names the source`() {
        val item = itemWithExtra(
            """{"imageHosts":{"imgbb":{"url":"https://i.ibb.co/a.jpg"},"pixvid":{"url":"https://pixvid.example/a.jpg"}}}""",
        )
        val target = bulkDownloadTarget(item, "pixvid", "filemoon")
        assertEquals("pixvid", target?.sourceKey)
        assertEquals("https://pixvid.example/a.jpg", target?.url)
    }

    @Test
    fun `bulk download falls to a host that holds the file, named`() {
        val item = itemWithExtra(
            """{"videoHosts":{"terabox":{"directUrl":"https://d.terabox.example/f.mp4"}}}""",
        ).copy(kind = "video", isVideo = true)
        val target = bulkDownloadTarget(item, "imgbb", "filemoon")
        assertEquals("terabox", target?.sourceKey)
    }

    @Test
    fun `bulk download of a link or empty item has no file target`() {
        val link = MediaItem(id = "x", kind = "link", isLink = true, linkUrl = "https://example.com")
        assertEquals(null, bulkDownloadTarget(link, "imgbb", "filemoon"))
        assertEquals(null, bulkDownloadTarget(MediaItem(id = "x"), "imgbb", "filemoon"))
    }

    @Test
    fun `bulk download of a scene takes the spz`() {
        val scene = MediaItem(id = "x", kind = "scene", spzUrl = "https://cdn.example/a.spz")
        assertEquals(
            "https://cdn.example/a.spz",
            bulkDownloadTarget(scene, "imgbb", "filemoon")?.url,
        )
    }
}
