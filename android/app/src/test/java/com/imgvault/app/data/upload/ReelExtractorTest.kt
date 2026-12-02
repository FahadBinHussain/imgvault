package com.imgvault.app.data.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the reel-page HTML parser (1.0.41). The parser is pure — no
 * Android, no network — so it runs in the JVM unit tests and the
 * extraction behaviour is pinned without a live Facebook page.
 */
class ReelExtractorTest {

    @Test
    fun `playable_url unescaped from Facebook JSON`() {
        val html = """{"playable_url":"https:\/\/video.xx.fbcdn.net\/v\/t42.1790-2\/123.mp4?oh=abc\u0026oe=def"}"""
        assertEquals(
            "https://video.xx.fbcdn.net/v/t42.1790-2/123.mp4?oh=abc&oe=def",
            extractVideoUrlFromHtml(html),
        )
    }

    @Test
    fun `hd url preferred over playable_url`() {
        val html = """{"browser_native_hd_url":"https://video.xx.fbcdn.net/hd.mp4","playable_url":"https://video.xx.fbcdn.net/sd.mp4"}"""
        assertEquals("https://video.xx.fbcdn.net/hd.mp4", extractVideoUrlFromHtml(html))
    }

    @Test
    fun `og video url found`() {
        val html = """<meta property="og:video:url" content="https://video.xx.fbcdn.net/og.mp4" />"""
        assertEquals("https://video.xx.fbcdn.net/og.mp4", extractVideoUrlFromHtml(html))
    }

    @Test
    fun `plain video tag is the fallback`() {
        val html = """<video src="https://cdn.example.com/clip.mp4"></video>"""
        assertEquals("https://cdn.example.com/clip.mp4", extractVideoUrlFromHtml(html))
    }

    @Test
    fun `blob video src is not a download`() {
        val html = """<video src="blob:https://www.facebook.com/abc"></video>"""
        assertNull(extractVideoUrlFromHtml(html))
    }

    @Test
    fun `no video anywhere returns null`() {
        assertNull(extractVideoUrlFromHtml("<html><body>just a page</body></html>"))
    }

    @Test
    fun `first url picked out of caption text`() {
        assertEquals(
            "https://www.facebook.com/reel/123456789/",
            extractFirstUrl("watch this https://www.facebook.com/reel/123456789/ so good"),
        )
        assertNull(extractFirstUrl("no link here at all"))
    }

    @Test
    fun `reel file name sanitized and capped`() {
        assertEquals("my reel _ title", sanitizeReelFileName("my reel / title"))
        assertTrue(sanitizeReelFileName("x".repeat(200)).length <= 120)
        assertEquals("reel", sanitizeReelFileName("").ifBlank { "reel" })
    }

    @Test
    fun `og title parsed for the file name`() {
        val html = """<meta property="og:title" content="Funny cat reel" />"""
        assertEquals("Funny cat reel", extractTitleFromHtml(html))
    }

    @Test
    fun `mime type follows the extracted file extension`() {
        assertEquals("video/mp4", videoMimeForFile("clip.mp4"))
        assertEquals("video/quicktime", videoMimeForFile("clip.mov"))
        assertEquals("video/webm", videoMimeForFile("clip.webm"))
        assertEquals("video/x-matroska", videoMimeForFile("clip.mkv"))
        assertEquals("video/mp4", videoMimeForFile("clip.unknown"))
    }

    @Test
    fun `image mime type follows the extracted file extension`() {
        assertEquals("image/jpeg", imageMimeForFile("photo.jpg"))
        assertEquals("image/jpeg", imageMimeForFile("photo.jpeg"))
        assertEquals("image/png", imageMimeForFile("photo.png"))
        assertEquals("image/gif", imageMimeForFile("photo.gif"))
        assertEquals("image/webp", imageMimeForFile("photo.webp"))
        assertEquals("image/jpeg", imageMimeForFile("photo.unknown"))
    }

    @Test
    fun `image file names are recognized by extension`() {
        assertTrue(isImageFileName("photo.jpg"))
        assertTrue(isImageFileName("photo.PNG"))
        assertFalse(isImageFileName("clip.mp4"))
        assertFalse(isImageFileName("song.mp3"))
    }

    @Test
    fun `og image secure url is the photo post image`() {
        val html = """<meta property="og:image:secure_url" content="https://scontent.xx.fbcdn.net/photo.jpg" />""" +
            """<meta property="og:image" content="https://scontent.xx.fbcdn.net/photo2.jpg" />"""
        assertEquals(
            listOf(
                "https://scontent.xx.fbcdn.net/photo.jpg",
                "https://scontent.xx.fbcdn.net/photo2.jpg",
            ),
            extractImageUrlsFromHtml(html),
        )
    }

    @Test
    fun `twitter image is the fallback when no og image`() {
        val html = """<meta name="twitter:image" content="https://cdn.example.com/card.jpg" />"""
        assertEquals(listOf("https://cdn.example.com/card.jpg"), extractImageUrlsFromHtml(html))
    }

    @Test
    fun `image urls are deduped and capped`() {
        val one = """<meta property="og:image" content="https://cdn.example.com/a.jpg" />"""
        val html = (1..7).joinToString("") { one.replace("a.jpg", "p$it.jpg") } + one
        val found = extractImageUrlsFromHtml(html)
        assertEquals(MAX_LINK_IMAGES, found.size)
        assertEquals(found.distinct(), found)
    }

    @Test
    fun `ui assets are not page images`() {
        val html = """<meta property="og:image" content="https://static.xx.fbcdn.net/rsrc.php/v4/yx/r/icon.svg" />""" +
            """<meta property="og:image" content="https://static.xx.fbcdn.net/images/logo.png" />""" +
            """<meta name="twitter:image" content="https://cdn.example.com/real.jpg" />"""
        assertEquals(listOf("https://cdn.example.com/real.jpg"), extractImageUrlsFromHtml(html))
    }

    @Test
    fun `no image meta returns empty`() {
        assertEquals(emptyList<String>(), extractImageUrlsFromHtml("<html><body>just a page</body></html>"))
    }

    @Test
    fun `extracted image link waits queued as an image bound for imgbb`() {
        // 1.0.46: a photo post completes the same way as a reel — QUEUED,
        // no upload — but as an image whose default destination is ImgBB.
        val link = QueuedUpload(
            id = "link-2",
            fileName = "https://www.facebook.com/share/p/abc",
            mimeType = "text/plain",
            sizeBytes = 40,
            sourceApp = "Facebook",
            sourceText = "https://www.facebook.com/share/p/abc",
            status = UploadStatus.EXTRACTING,
        )
        val file = java.io.File.createTempFile("photo", ".jpg").apply { writeBytes(ByteArray(10)) }
        try {
            val done = completeLinkExtraction(
                link,
                file,
                mimeType = imageMimeForFile(file.name),
                defaultDestination = UploadDestination.IMGBB,
            )
            assertEquals(UploadStatus.QUEUED, done.status)
            assertEquals("image/jpeg", done.mimeType)
            assertEquals(UploadDestination.IMGBB, done.destination)
            assertFalse(done.isLinkOnly)
        } finally {
            file.delete()
        }
    }
}
