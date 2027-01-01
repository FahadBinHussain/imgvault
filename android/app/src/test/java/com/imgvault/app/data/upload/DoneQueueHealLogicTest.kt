package com.imgvault.app.data.upload

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.resolve.ResolveHostFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DONE-queue verification (1.0.104): a DONE row the user cannot
 * retry must heal itself or flip loud — never stand as a false
 * success. Timing separates intent (trashed after DONE = settled)
 * from the defect (trashed before DONE = uploaded content has no
 * visible row, the Dodo case).
 */
class DoneQueueHealLogicTest {

    private val doneMs = 1_767_300_000_000L // 2026-01-01-ish epoch ms

    private fun doneItem(
        heartbeatAtMs: Long = doneMs,
        sizeBytes: Long = 416_635L,
        sourceText: String = "https://www.facebook.com/share/1CnUvJ4xHg/",
    ) = QueuedUpload(
        id = "queue-1",
        fileName = "Dodo & Lulu - kiss.png",
        mimeType = "image/png",
        sizeBytes = sizeBytes,
        sourceApp = "Facebook",
        sourceText = sourceText,
        localFileName = "Dodo & Lulu - kiss.png",
        status = UploadStatus.DONE,
        destination = UploadDestination.TERABOX,
        title = "Dodo & Lulu - kiss",
        heartbeatAtMs = heartbeatAtMs,
    )

    private fun row(
        id: String = "android-share-queue-1",
        deletedAt: String = "",
        fileSize: Long? = 416_635L,
        sha256: String = "",
    ) = MediaItem(
        id = id,
        fileName = "Dodo & Lulu - kiss.png",
        fileSize = fileSize,
        deletedAt = deletedAt,
        sha256 = sha256,
    )

    @Test
    fun `done plus trashed before done is unhealthy`() {
        // trash at 00:15, DONE written hours later (the retry)
        val verdict = judgeDoneQueueItem(
            doneItem(),
            listOf(row(deletedAt = "2025-12-31T18:15:20Z")),
        )
        assertEquals(DoneQueueHealth.UNHEALTHY, verdict.health)
        assertTrue(verdict.reason.contains("trash from before"))
    }

    @Test
    fun `done plus trashed after done is settled, never resurrected`() {
        val verdict = judgeDoneQueueItem(
            doneItem(),
            listOf(row(deletedAt = "2027-01-02T00:00:00Z")),
        )
        assertEquals(DoneQueueHealth.SETTLED_AFTER_DONE, verdict.health)
    }

    @Test
    fun `done plus healthy visible row is a no-op`() {
        val verdict = judgeDoneQueueItem(doneItem(), listOf(row()))
        assertEquals(DoneQueueHealth.HEALTHY, verdict.health)
    }

    @Test
    fun `done plus healed row verifies healthy on the next sweep`() {
        // idempotency: the deterministic heal row is related + visible
        val healed = row(id = "android-share-queue-1-heal-0123456789ab")
        val verdict = judgeDoneQueueItem(
            doneItem(),
            listOf(row(deletedAt = "2025-12-31T18:15:20Z"), healed),
        )
        assertEquals(DoneQueueHealth.HEALTHY, verdict.health)
    }

    @Test
    fun `done plus no row at all is unhealthy`() {
        val verdict = judgeDoneQueueItem(doneItem(), emptyList())
        assertEquals(DoneQueueHealth.UNHEALTHY, verdict.health)
        assertTrue(verdict.reason.contains("no gallery row"))
    }

    @Test
    fun `done plus visible size mismatch is unhealthy`() {
        val verdict = judgeDoneQueueItem(
            doneItem(),
            listOf(row(fileSize = 123L)),
        )
        assertEquals(DoneQueueHealth.UNHEALTHY, verdict.health)
    }

    @Test
    fun `vault upload done rows are skipped`() {
        val verdict = judgeDoneQueueItem(
            doneItem().copy(uploadToVault = true),
            emptyList(),
        )
        assertEquals(DoneQueueHealth.SKIPPED, verdict.health)
    }

    @Test
    fun `orphan rename variant at the uploaded size is the heal candidate`() {
        val orphan = ResolveHostFile(
            destination = UploadDestination.TERABOX,
            id = "fs-2",
            name = "Dodo & Lulu - kiss (1).png",
            sizeBytes = 416_635L,
            path = "/Dodo & Lulu - kiss (1).png",
            folder = "/",
        )
        val otherSize = orphan.copy(id = "fs-3", sizeBytes = 999L)
        val otherHost = orphan.copy(
            id = "fs-4",
            destination = UploadDestination.UDROP,
        )
        val candidates = doneHealCandidates(
            doneItem(),
            listOf(orphan, otherSize, otherHost),
        )
        assertEquals(listOf(orphan), candidates)
    }

    @Test
    fun `ambiguous candidates are all returned for the loud flip`() {
        val a = ResolveHostFile(
            destination = UploadDestination.TERABOX,
            id = "fs-1",
            name = "Dodo & Lulu - kiss.png",
            sizeBytes = 416_635L,
            path = "/Dodo & Lulu - kiss.png",
        )
        val b = a.copy(
            id = "fs-2",
            name = "Dodo & Lulu - kiss (1).png",
            path = "/Dodo & Lulu - kiss (1).png",
        )
        assertEquals(2, doneHealCandidates(doneItem(), listOf(a, b)).size)
    }

    @Test
    fun `heal row id is deterministic per queue row and host file`() {
        val file = ResolveHostFile(
            destination = UploadDestination.TERABOX,
            id = "fs-2",
            name = "Dodo & Lulu - kiss (1).png",
            sizeBytes = 416_635L,
            path = "/Dodo & Lulu - kiss (1).png",
        )
        assertEquals(doneHealRowId(doneItem(), file), doneHealRowId(doneItem(), file))
        assertTrue(doneHealRowId(doneItem(), file).startsWith("android-share-queue-1-heal-"))
    }

    @Test
    fun `name variants match rename copies only`() {
        assertTrue(hostNameVariantMatches("a b.png", "a b.png"))
        assertTrue(hostNameVariantMatches("a b.png", "a b (12).png"))
        assertFalse(hostNameVariantMatches("a b.png", "a b (1).jpg"))
        assertFalse(hostNameVariantMatches("a b.png", "a c (1).png"))
        assertFalse(hostNameVariantMatches("a b.png", "a b copy.png"))
    }

    @Test
    fun `needs attention error names the repair path`() {
        val withLink = doneNeedsAttentionError(
            doneItem(),
            "no gallery row exists for this uploaded item",
            "No matching file was found on TeraBox.",
        )
        assertTrue(withLink.startsWith("Needs attention:"))
        assertTrue(withLink.contains("Tap Repair to re-download"))
        val noLink = doneNeedsAttentionError(
            doneItem(sourceText = ""),
            "no gallery row exists for this uploaded item",
            "No matching file was found on TeraBox.",
        )
        assertTrue(noLink.contains("re-share the file"))
    }
}
