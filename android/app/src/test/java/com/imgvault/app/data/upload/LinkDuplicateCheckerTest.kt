package com.imgvault.app.data.upload

import com.imgvault.app.data.GalleryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the link-dup check at intake (1.0.50) — the extension's
 * `hasSavedLinkByUrl` / `hasSavedLinkByUrlNeon`, same canonicalization,
 * same active-only rule. The Neon half is the pure [isSavedLink] over
 * the rows the query returns; the query itself is pinned by its filter
 * (a trashed link never reaches the matcher).
 */
class LinkDuplicateCheckerTest {

    private fun queuedLink(
        url: String,
        status: UploadStatus = UploadStatus.QUEUED,
    ) = QueuedUpload(
        id = "q1",
        fileName = url.take(80),
        mimeType = "text/plain",
        sizeBytes = url.length.toLong(),
        sourceApp = "Instagram",
        sourceText = url,
        status = status,
    )

    private fun savedRow(
        linkUrl: String = "",
        sourcePageUrl: String = "",
        linkUrlCanonical: String = "",
        isVaulted: Boolean = false,
    ) = SavedLinkRow(linkUrl, sourcePageUrl, linkUrlCanonical, isVaulted)

    // --- queue half -------------------------------------------------------

    @Test
    fun `same link waiting in the queue blocks`() {
        val queued = listOf(queuedLink("https://www.instagram.com/reel/ABC123/"))
        assertNotNull(findQueuedLinkDuplicate("https://www.instagram.com/reel/ABC123/", queued))
    }

    @Test
    fun `queue dup matches across tracking params fragment and host case`() {
        val queued = listOf(queuedLink("https://www.instagram.com/reel/ABC123/?utm_source=ig"))
        assertNotNull(
            findQueuedLinkDuplicate(
                "https://WWW.instagram.com/reel/ABC123#frag",
                queued,
            ),
        )
    }

    @Test
    fun `queue dup counts extracting and uploading rows too`() {
        val queued = listOf(
            queuedLink("https://example.com/a", UploadStatus.EXTRACTING),
            queuedLink("https://example.com/b", UploadStatus.UPLOADING),
        )
        assertNotNull(findQueuedLinkDuplicate("https://example.com/a", queued))
        assertNotNull(findQueuedLinkDuplicate("https://example.com/b", queued))
    }

    @Test
    fun `failed queue row does not block a re-share`() {
        // its extraction failed (or its upload failed) — re-sharing is a
        // retry, not a duplicate.
        val queued = listOf(queuedLink("https://example.com/a", UploadStatus.FAILED))
        assertNull(findQueuedLinkDuplicate("https://example.com/a", queued))
    }

    @Test
    fun `done queue row does not block - neon owns that`() {
        // a DONE row's gallery row is the Neon check's job; the queue
        // half only stops a link that is still in flight.
        val queued = listOf(queuedLink("https://example.com/a", UploadStatus.DONE))
        assertNull(findQueuedLinkDuplicate("https://example.com/a", queued))
    }

    @Test
    fun `different link in the queue does not block`() {
        val queued = listOf(queuedLink("https://example.com/a"))
        assertNull(findQueuedLinkDuplicate("https://example.com/b", queued))
    }

    @Test
    fun `plain shared text is not a link dup`() {
        val queued = listOf(queuedLink("https://example.com/a"))
        assertNull(findQueuedLinkDuplicate("just some words", queued))
        assertNull(findQueuedLinkDuplicate("", queued))
    }

    @Test
    fun `file share with the same text is not a link dup`() {
        val fileRow = QueuedUpload(
            id = "f1",
            fileName = "pic.jpg",
            mimeType = "image/jpeg",
            sizeBytes = 10L,
            sourceApp = "Files",
            sourceText = "https://example.com/a",
            localFileName = "pic.jpg",
            status = UploadStatus.QUEUED,
        )
        assertFalse(fileRow.isLinkOnly)
        assertNull(findQueuedLinkDuplicate("https://example.com/a", listOf(fileRow)))
    }

    // --- Neon half --------------------------------------------------------

    @Test
    fun `neon link url match blocks`() {
        val rows = listOf(savedRow(linkUrl = "https://example.com/post/1"))
        assertTrue(isSavedLink("https://example.com/post/1", rows))
    }

    @Test
    fun `neon source page url match blocks`() {
        val rows = listOf(savedRow(sourcePageUrl = "https://example.com/post/1"))
        assertTrue(isSavedLink("https://example.com/post/1/", rows))
    }

    @Test
    fun `neon stored canonical match blocks`() {
        val rows = listOf(savedRow(linkUrlCanonical = "https://example.com/post/1"))
        assertTrue(isSavedLink("https://example.com/post/1?utm_source=x", rows))
    }

    @Test
    fun `neon match survives tracking params and host case`() {
        val rows = listOf(savedRow(linkUrl = "https://EXAMPLE.com/post/1/?utm_medium=y&gclid=z"))
        assertTrue(isSavedLink("https://example.com/post/1", rows))
    }

    @Test
    fun `neon vaulted link row does not block`() {
        val rows = listOf(savedRow(linkUrl = "https://example.com/post/1", isVaulted = true))
        assertFalse(isSavedLink("https://example.com/post/1", rows))
    }

    @Test
    fun `neon different link does not block`() {
        val rows = listOf(savedRow(linkUrl = "https://example.com/post/1"))
        assertFalse(isSavedLink("https://example.com/post/2", rows))
    }

    @Test
    fun `neon empty target never matches`() {
        val rows = listOf(savedRow(linkUrl = "https://example.com/post/1"))
        assertFalse(isSavedLink("", rows))
        assertFalse(isSavedLink("   ", rows))
    }

    @Test
    fun `saved link query reads active link rows only`() {
        // the trashed-link-does-NOT-block rule lives in this filter: a
        // trashed link never reaches isSavedLink at all.
        assertTrue(GalleryRepository.SAVED_LINK_SQL.contains("is_link = true"))
        assertTrue(GalleryRepository.SAVED_LINK_SQL.contains("deleted_at is null"))
    }

    // --- canonicalization (the extension's rules) -------------------------

    @Test
    fun `canonicalization drops fragment tracking params and default port`() {
        assertEquals(
            "https://example.com/post/1",
            canonicalizeLinkUrl("https://EXAMPLE.com:443/post/1/?utm_source=x&fbclid=y#frag"),
        )
        assertEquals(
            "http://example.com/post/1",
            canonicalizeLinkUrl("http://example.com:80/post/1/"),
        )
    }

    @Test
    fun `canonicalization keeps meaningful query keys`() {
        assertEquals(
            "https://example.com/watch?v=abc",
            canonicalizeLinkUrl("https://example.com/watch?v=abc&utm_campaign=z"),
        )
    }
}
