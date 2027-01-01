package com.imgvault.app.data.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity #7: multi-leg result accounting — partial success is first-class. */
class MultiHostUploadTest {

    @Test
    fun `partial success succeeds and names landed and missing hosts`() {
        val outcome = multiHostOutcome(
            landed = listOf(UploadDestination.TERABOX, UploadDestination.UDROP),
            failures = listOf(
                HostLegFailure(UploadDestination.FILEMOON, "HTTP 500"),
            ),
        )
        assertTrue(outcome.succeeded)
        assertEquals(
            "Saved to TeraBox, UDrop · missing Filemoon: HTTP 500",
            outcome.warningLine,
        )
    }

    @Test
    fun `zero landed legs fails naming every leg`() {
        val outcome = multiHostOutcome(
            landed = emptyList(),
            failures = listOf(
                HostLegFailure(UploadDestination.TERABOX, "session expired"),
                HostLegFailure(UploadDestination.TELEGRAM, "over the cap"),
            ),
        )
        assertFalse(outcome.succeeded)
        assertEquals(
            "No host copy landed — TeraBox: session expired; Telegram: over the cap",
            outcome.failureLine,
        )
    }

    @Test
    fun `a landed host is never also reported missing and duplicates collapse`() {
        val outcome = multiHostOutcome(
            landed = listOf(UploadDestination.TERABOX, UploadDestination.TERABOX),
            failures = listOf(
                HostLegFailure(UploadDestination.TERABOX, "stale failure"),
                HostLegFailure(UploadDestination.IMGBB, "bad key"),
                HostLegFailure(UploadDestination.IMGBB, "bad key again"),
            ),
        )
        assertEquals(listOf(UploadDestination.TERABOX), outcome.landed)
        assertEquals(1, outcome.failures.size)
        assertEquals(UploadDestination.IMGBB, outcome.failures.single().destination)
    }

    @Test
    fun `kind partition separates eligible from named ineligible legs`() {
        val partition = partitionDestinationsForKind(
            listOf(
                UploadDestination.TERABOX,
                UploadDestination.IMGBB,
                UploadDestination.FILEMOON,
                UploadDestination.IMGBB,
            ),
            UploadKind.VIDEO,
        )
        assertEquals(
            listOf(UploadDestination.TERABOX, UploadDestination.FILEMOON),
            partition.eligible,
        )
        assertEquals(1, partition.rejected.size)
        assertEquals(UploadDestination.IMGBB, partition.rejected.single().destination)
        assertTrue(partition.rejected.single().reason.contains("can't take this video"))
    }

    @Test
    fun `gallery landing note is named even on a clean upload`() {
        // 1.0.101: the existing-row update must show in the queue
        // result, never merge silently behind "Uploaded to TeraBox"
        val outcome = multiHostOutcome(
            landed = listOf(UploadDestination.TERABOX),
            failures = emptyList(),
            note = galleryLandingNote(
                com.imgvault.app.data.InsertUploadedOutcome.UPDATED_EXISTING,
            ),
        )
        assertTrue(outcome.succeeded)
        assertEquals(
            "Already in the gallery — existing item updated and moved to the top",
            outcome.warningLine,
        )
        assertEquals(
            "",
            galleryLandingNote(
                com.imgvault.app.data.InsertUploadedOutcome.INSERTED,
            ),
        )
    }

    @Test
    fun `different content and repair landings are named in the queue result`() {
        // 1.0.103: a retry with different correct content lands as
        // its own item (the earlier row untouched), and a row that
        // failed verification is repaired into a fresh item — both
        // say so instead of hiding behind "Uploaded to TeraBox"
        assertEquals(
            "Different content than the earlier item — added as a new gallery item",
            galleryLandingNote(
                com.imgvault.app.data.InsertUploadedOutcome.DIFFERENT_CONTENT_NEW_ITEM,
            ),
        )
        assertEquals(
            "Gallery row did not verify — added as a new gallery item",
            galleryLandingNote(
                com.imgvault.app.data.InsertUploadedOutcome.REPAIRED_NEW_ITEM,
            ),
        )
        val outcome = multiHostOutcome(
            landed = listOf(UploadDestination.TERABOX),
            failures = emptyList(),
            note = galleryLandingNote(
                com.imgvault.app.data.InsertUploadedOutcome.DIFFERENT_CONTENT_NEW_ITEM,
            ),
        )
        assertTrue(outcome.succeeded)
        assertEquals(
            "Different content than the earlier item — added as a new gallery item",
            outcome.warningLine,
        )
    }

    @Test
    fun `clean multi-host upload has no warning`() {
        val outcome = multiHostOutcome(
            landed = listOf(UploadDestination.PIXVID, UploadDestination.IMGBB),
            failures = emptyList(),
        )
        assertTrue(outcome.succeeded)
        assertEquals("", outcome.warningLine)
    }
}
