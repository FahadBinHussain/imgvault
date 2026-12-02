package com.imgvault.app.data.upload

import org.junit.Assert.assertEquals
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
}
