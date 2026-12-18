package com.imgvault.app.data.link

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPreviewTest {

    private val now = 1_774_000_000_000L // fixed "now" for the gate tests

    private fun gatedItem(retryAt: Long): MediaItem {
        val extra = Json.parseToJsonElement("""{"linkPreviewRetryAt":$retryAt}""").jsonObject
        return MediaItem(id = "x", extra = extra)
    }

    // --- 7-day gate ----------------------------------------------------------------

    @Test
    fun `a future retry timestamp gates the refresh`() {
        assertTrue(isLinkPreviewRefreshGated(gatedItem(now + 1000), now))
    }

    @Test
    fun `a past retry timestamp does not gate`() {
        assertFalse(isLinkPreviewRefreshGated(gatedItem(now - 1000), now))
    }

    @Test
    fun `a retry timestamp of exactly now does not gate`() {
        assertFalse(isLinkPreviewRefreshGated(gatedItem(now), now))
    }

    @Test
    fun `no retry timestamp does not gate`() {
        assertFalse(isLinkPreviewRefreshGated(MediaItem(id = "x"), now))
    }

    @Test
    fun `a non-numeric retry value does not gate`() {
        val extra = Json.parseToJsonElement("""{"linkPreviewRetryAt":"soon"}""").jsonObject
        assertFalse(isLinkPreviewRefreshGated(MediaItem(id = "x", extra = extra), now))
    }

    @Test
    fun `the retry window is exactly 7 days`() {
        assertEquals(7L * 24 * 60 * 60 * 1000, LINK_PREVIEW_RETRY_MS)
        assertEquals("linkPreviewRetryAt", LINK_PREVIEW_RETRY_EXTRA_KEY)
    }

    // --- refresh plan ---------------------------------------------------------------

    @Test
    fun `a fresh different url is stored`() {
        val item = MediaItem(id = "x", linkPreviewImageUrl = "https://old.example/dead.jpg")
        val plan = planLinkPreviewRefresh(item, "https://new.example/fresh.jpg", "https://old.example/dead.jpg", now)
        assertEquals(LinkPreviewPlan.Update("https://new.example/fresh.jpg"), plan)
    }

    @Test
    fun `a page with no usable image is gated for 7 days`() {
        val item = MediaItem(id = "x", linkPreviewImageUrl = "https://old.example/dead.jpg")
        val plan = planLinkPreviewRefresh(item, "", "https://old.example/dead.jpg", now)
        assertEquals(LinkPreviewPlan.Gate(now + LINK_PREVIEW_RETRY_MS, "no-image"), plan)
    }

    @Test
    fun `an extraction that returns the failed url is gated, never re-stored`() {
        val item = MediaItem(id = "x", linkPreviewImageUrl = "https://old.example/dead.jpg")
        val plan = planLinkPreviewRefresh(item, "https://old.example/dead.jpg", "https://old.example/dead.jpg", now)
        assertEquals(LinkPreviewPlan.Gate(now + LINK_PREVIEW_RETRY_MS, "same-as-stored"), plan)
    }

    @Test
    fun `an extraction that returns the stored url is gated, never re-stored`() {
        val item = MediaItem(id = "x", linkPreviewImageUrl = "https://old.example/dead.jpg")
        val plan = planLinkPreviewRefresh(item, "https://old.example/dead.jpg", "", now)
        assertEquals(LinkPreviewPlan.Gate(now + LINK_PREVIEW_RETRY_MS, "same-as-stored"), plan)
    }

    @Test
    fun `a fresh url different from both stored and failed is stored`() {
        val item = MediaItem(id = "x", linkPreviewImageUrl = "https://stored.example/a.jpg")
        val plan = planLinkPreviewRefresh(item, "https://fresh.example/b.jpg", "https://failed.example/c.jpg", now)
        assertEquals(LinkPreviewPlan.Update("https://fresh.example/b.jpg"), plan)
    }

    // --- meta-image extractor (extractMetaImageFromHtml port) -------------------------

    @Test
    fun `og image secure url wins over plain og image`() {
        val html = """
            <meta property="og:image" content="https://example.com/plain.jpg">
            <meta property="og:image:secure_url" content="https://example.com/secure.jpg">
        """.trimIndent()
        assertEquals("https://example.com/secure.jpg", extractMetaImageFromHtml(html, "https://example.com/page"))
    }

    @Test
    fun `og image url beats twitter image`() {
        val html = """
            <meta name="twitter:image" content="https://example.com/tw.jpg">
            <meta property="og:image:url" content="https://example.com/ogurl.jpg">
        """.trimIndent()
        assertEquals("https://example.com/ogurl.jpg", extractMetaImageFromHtml(html, "https://example.com/page"))
    }

    @Test
    fun `a relative og image resolves against the page url`() {
        val html = """<meta property="og:image" content="/img/og.jpg">"""
        assertEquals(
            "https://example.com/img/og.jpg",
            extractMetaImageFromHtml(html, "https://example.com/articles/one"),
        )
    }

    @Test
    fun `twitter image src is tried before plain twitter image`() {
        val html = """
            <meta name="twitter:image" content="https://example.com/tw.jpg">
            <meta name="twitter:image:src" content="https://example.com/twsrc.jpg">
        """.trimIndent()
        assertEquals("https://example.com/twsrc.jpg", extractMetaImageFromHtml(html, "https://example.com/page"))
    }

    @Test
    fun `link rel image_src is a candidate`() {
        val html = """<link rel="image_src" href="https://example.com/src.jpg">"""
        assertEquals("https://example.com/src.jpg", extractMetaImageFromHtml(html, "https://example.com/page"))
    }

    @Test
    fun `the img fallback skips data urls and logos`() {
        val html = """
            <img src="data:image/png;base64,AAA">
            <img src="https://example.com/logo.png">
            <img src="/photos/real.jpg">
        """.trimIndent()
        assertEquals(
            "https://example.com/photos/real.jpg",
            extractMetaImageFromHtml(html, "https://example.com/page"),
        )
    }

    @Test
    fun `a page with no image returns empty`() {
        val html = "<html><head><title>nothing here</title></head><body>text</body></html>"
        assertEquals("", extractMetaImageFromHtml(html, "https://example.com/page"))
    }

    @Test
    fun `failure note names each class, never one generic line`() {
        assertEquals(
            "page responded HTTP 403",
            linkPreviewFailureNote("page responded HTTP 403", null),
        )
        assertEquals(
            "No preview image on the page, rendered either " +
                "(plain fetch: page responded HTTP 403)",
            linkPreviewFailureNote(
                "page responded HTTP 403",
                RenderedPreviewOutcome.NoImage,
            ),
        )
        assertEquals(
            "Preview scrape failed: rendered page did not load " +
                "(plain fetch: no preview image in the page HTML)",
            linkPreviewFailureNote(
                "no preview image in the page HTML",
                RenderedPreviewOutcome.Failed("rendered page did not load"),
            ),
        )
        assertEquals(
            "Page still serves the same preview image that failed to load",
            linkPreviewFailureNote(
                "no preview image in the page HTML",
                RenderedPreviewOutcome.Found("https://old.example/dead.jpg"),
            ),
        )
    }

    @Test
    fun `favicon is the origin favicon ico`() {
        assertEquals(
            "https://example.com/favicon.ico",
            faviconUrlFor("https://example.com/some/post?x=1"),
        )
        assertEquals(
            "http://localhost:8080/favicon.ico",
            faviconUrlFor("http://localhost:8080/post"),
        )
        assertEquals("", faviconUrlFor("not a url"))
    }
}
