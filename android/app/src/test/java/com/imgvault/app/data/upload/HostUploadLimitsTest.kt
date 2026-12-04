package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pins the Telegram limits + per-host upload caps — a port of
 * `packages/shared/telegramLimits.js` and
 * `packages/shared/hostUploadLimits.js`. Pure logic, no token, no
 * network: every rule the worker and the modal enforce before a byte
 * goes out.
 */
class HostUploadLimitsTest {

    private val mb = 1024L * 1024

    private fun assertThrowsWith(expected: String, block: () -> Unit) {
        try {
            block()
        } catch (e: ImgVaultException) {
            assertTrue("expected message to contain [$expected], was [${e.message}]", e.message.orEmpty().contains(expected))
            return
        }
        fail("expected ImgVaultException containing [$expected]")
    }

    // --- sendVideo vs sendDocument selection ---

    @Test
    fun `mp4 by extension goes sendVideo`() {
        assertEquals("sendVideo", telegramUploadMethod("clip.mp4", ""))
        assertEquals("video", telegramUploadField("CLIP.MP4", ""))
    }

    @Test
    fun `video mp4 mime without extension goes sendVideo`() {
        assertEquals("sendVideo", telegramUploadMethod("clip", "video/mp4"))
    }

    @Test
    fun `mov webm mkv stay sendDocument`() {
        assertEquals("sendDocument", telegramUploadMethod("clip.mov", "video/quicktime"))
        assertEquals("sendDocument", telegramUploadMethod("clip.webm", "video/webm"))
        assertEquals("sendDocument", telegramUploadMethod("clip.mkv", "video/x-matroska"))
    }

    @Test
    fun `images are always documents even with a video mime`() {
        assertEquals("sendDocument", telegramUploadMethod("photo.jpg", "video/mp4"))
        assertEquals("sendDocument", telegramUploadMethod("photo.png", "image/png"))
        assertEquals("sendDocument", telegramUploadMethod("anim.webp", "image/webp"))
    }

    // --- 20 MB getFile gate boundary ---

    @Test
    fun `document at exactly 20 MB passes the gate`() {
        assertTelegramUploadSize(20 * mb, "notes.pdf", "application/pdf")
    }

    @Test
    fun `document one byte over 20 MB fails naming the getFile cap`() {
        assertThrowsWith("getFile") {
            assertTelegramUploadSize(20 * mb + 1, "notes.pdf", "application/pdf")
        }
        assertThrowsWith("20.0 MB") {
            assertTelegramUploadSize(25 * mb, "clip.mov", "video/quicktime")
        }
    }

    @Test
    fun `mp4 at exactly 50 MB passes, one byte over fails naming the 50 MB cap`() {
        assertTelegramUploadSize(50 * mb, "clip.mp4", "video/mp4")
        assertThrowsWith("50.0 MB") {
            assertTelegramUploadSize(50 * mb + 1, "clip.mp4", "video/mp4")
        }
    }

    @Test
    fun `a 25 MB mp4 passes the gate a 25 MB document fails`() {
        assertTelegramUploadSize(25 * mb, "clip.mp4", "video/mp4")
        assertThrowsWith("getFile") {
            assertTelegramUploadSize(25 * mb, "clip.mov", "video/quicktime")
        }
    }

    // --- per-host partition ---

    @Test
    fun `telegram rejects an over-20 MB document with a named reason`() {
        val partition = partitionHostsByUploadLimit(
            listOf(UploadDestination.TELEGRAM),
            25 * mb, "clip.mov", "video/quicktime",
        )
        assertTrue(partition.accepted.isEmpty())
        assertEquals(1, partition.rejected.size)
        val reason = partition.rejected.first().reason
        assertTrue(reason.contains("Telegram"))
        assertTrue(reason.contains("25.0 MB"))
        assertTrue(reason.contains("20.0 MB"))
    }

    @Test
    fun `telegram accepts a 25 MB mp4 and a 10 MB document`() {
        val mp4 = partitionHostsByUploadLimit(
            listOf(UploadDestination.TELEGRAM),
            25 * mb, "clip.mp4", "video/mp4",
        )
        assertEquals(listOf(UploadDestination.TELEGRAM), mp4.accepted)
        assertTrue(mp4.rejected.isEmpty())
        val doc = partitionHostsByUploadLimit(
            listOf(UploadDestination.TELEGRAM),
            10 * mb, "notes.pdf", "application/pdf",
        )
        assertEquals(listOf(UploadDestination.TELEGRAM), doc.accepted)
    }

    @Test
    fun `imgbb rejects over 32 MB, accepts exactly 32 MB`() {
        val over = partitionHostsByUploadLimit(
            listOf(UploadDestination.IMGBB),
            32 * mb + 1, "photo.png", "image/png",
        )
        assertTrue(over.accepted.isEmpty())
        assertTrue(over.rejected.first().reason.contains("32.0 MB"))
        val at = partitionHostsByUploadLimit(
            listOf(UploadDestination.IMGBB),
            32 * mb, "photo.png", "image/png",
        )
        assertEquals(listOf(UploadDestination.IMGBB), at.accepted)
    }

    @Test
    fun `hosts with no published cap pass a 900 MB file through`() {
        val partition = partitionHostsByUploadLimit(
            listOf(
                UploadDestination.TERABOX,
                UploadDestination.PIXVID,
                UploadDestination.FILEMOON,
                UploadDestination.UDROP,
            ),
            900 * mb, "big.mkv", "video/x-matroska",
        )
        assertEquals(
            listOf(
                UploadDestination.TERABOX,
                UploadDestination.PIXVID,
                UploadDestination.FILEMOON,
                UploadDestination.UDROP,
            ),
            partition.accepted,
        )
        assertTrue(partition.rejected.isEmpty())
    }

    @Test
    fun `no published cap means describe returns null`() {
        assertNull(describeHostUploadLimit(UploadDestination.TERABOX, "big.mkv", "video/x-matroska"))
        assertNull(describeHostUploadLimit(UploadDestination.PIXVID, "photo.png", "image/png"))
        assertNull(describeHostUploadLimit(UploadDestination.FILEMOON, "clip.mp4", "video/mp4"))
        assertNull(describeHostUploadLimit(UploadDestination.UDROP, "clip.mp4", "video/mp4"))
    }

    @Test
    fun `filemoon rejects a non-video with the kind named`() {
        val partition = partitionHostsByUploadLimit(
            listOf(UploadDestination.FILEMOON),
            1 * mb, "song.m4a", "audio/mp4",
        )
        assertTrue(partition.accepted.isEmpty())
        assertTrue(partition.rejected.first().reason.contains("Filemoon only takes video files"))
        val video = partitionHostsByUploadLimit(
            listOf(UploadDestination.FILEMOON),
            1 * mb, "clip.mp4", "video/mp4",
        )
        assertEquals(listOf(UploadDestination.FILEMOON), video.accepted)
    }

    @Test
    fun `partition splits a mixed list and keeps the order`() {
        val partition = partitionHostsByUploadLimit(
            listOf(
                UploadDestination.TERABOX,
                UploadDestination.TELEGRAM,
                UploadDestination.IMGBB,
            ),
            40 * mb, "clip.mov", "video/quicktime",
        )
        assertEquals(listOf(UploadDestination.TERABOX), partition.accepted)
        assertEquals(
            listOf(UploadDestination.TELEGRAM, UploadDestination.IMGBB),
            partition.rejected.map { it.destination },
        )
    }

    @Test
    fun `checkHostUploadLimit throws the named reason, passes when accepted`() {
        assertThrowsWith("Telegram cannot take this file") {
            checkHostUploadLimit(UploadDestination.TELEGRAM, 25 * mb, "clip.mov", "video/quicktime")
        }
        checkHostUploadLimit(UploadDestination.TERABOX, 900 * mb, "big.mkv", "video/x-matroska")
    }

    @Test
    fun `unknown kind never rejects on kind alone`() {
        // the modal before the file is read: no mime, no rejection.
        val partition = partitionHostsByUploadLimit(
            listOf(UploadDestination.FILEMOON),
            1 * mb, "clip.mp4", "",
        )
        assertEquals(listOf(UploadDestination.FILEMOON), partition.accepted)
    }

    // --- byte formatting (identical to the JS on every platform) ---

    @Test
    fun `formatBytesForError matches the shared formatter`() {
        assertEquals("20.0 MB", formatBytesForError(20 * mb))
        assertEquals("50.0 MB", formatBytesForError(50 * mb))
        assertEquals("900.0 MB", formatBytesForError(900 * mb))
        assertEquals("2.00 GB", formatBytesForError(2L * 1024 * 1024 * 1024))
        assertEquals("512 KB", formatBytesForError(512 * 1024))
        assertEquals("42 B", formatBytesForError(42))
    }

    // --- post-page detection (the player skip) ---

    @Test
    fun `t me post pages are detected, cdn links are not`() {
        assertTrue(isTelegramPostPageUrl("https://t.me/mychannel/123"))
        assertTrue(isTelegramPostPageUrl("https://t.me/c/3959088547/123"))
        assertFalse(isTelegramPostPageUrl("https://cdn1.telesco.pe/file/abc.mp4"))
        assertFalse(isTelegramPostPageUrl("https://example.com/video.mp4"))
    }

    @Test
    fun `numeric channel detection and bare id`() {
        assertTrue(isNumericTelegramChannel("-1003959088547"))
        assertTrue(isNumericTelegramChannel("3959088547"))
        assertFalse(isNumericTelegramChannel("mychannel"))
        assertFalse(isNumericTelegramChannel("@mychannel"))
        assertEquals("3959088547", telegramChannelBareId("-1003959088547"))
        assertEquals("3959088547", telegramChannelBareId("3959088547"))
        assertEquals("", telegramChannelBareId("mychannel"))
    }

    @Test
    fun `post page url shape per channel kind`() {
        assertEquals("https://t.me/mychannel/123", telegramPostPageUrl("mychannel", 123))
        assertEquals("https://t.me/mychannel/123", telegramPostPageUrl("@mychannel", 123))
        assertEquals("https://t.me/c/3959088547/123", telegramPostPageUrl("-1003959088547", 123))
        assertEquals("", telegramPostPageUrl("mychannel", 0))
    }
}
