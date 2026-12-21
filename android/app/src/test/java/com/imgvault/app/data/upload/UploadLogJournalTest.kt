package com.imgvault.app.data.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadLogJournalTest {

    private fun entry(id: String, at: Long, message: String = "ok") = UploadLogEntry(
        id = id,
        queueId = "q-$id",
        itemTitle = "Item $id",
        hosts = listOf("terabox"),
        status = UploadLogStatus.SUCCESS.name,
        message = message,
        createdAtMs = at,
    )

    @Test
    fun `log retention is newest first and count bounded`() {
        var entries = emptyList<UploadLogEntry>()
        repeat(205) { index ->
            entries = appendUploadLogEntry(entries, entry("$index", index.toLong()))
        }
        assertEquals(UPLOAD_LOG_MAX_ENTRIES, entries.size)
        assertEquals("204", entries.first().id)
        assertEquals("5", entries.last().id)
    }

    @Test
    fun `log retention drops entries older than ninety days`() {
        val now = UPLOAD_LOG_MAX_AGE_MS + 10_000
        val entries = appendUploadLogEntry(
            listOf(entry("old", 0), entry("fresh", now - 1_000)),
            entry("new", now),
            nowMs = now,
        )
        assertEquals(listOf("new", "fresh"), entries.map { it.id })
    }

    @Test
    fun `log messages strip signed queries and credentials`() {
        val clean = sanitizeUploadLogMessage(
            "failed https://cdn.example/file.mp4?sign=secret-value token=abc123 Bearer xyz.123",
        )
        assertTrue(clean.contains("https://cdn.example/file.mp4"))
        assertFalse(clean.contains("secret-value"))
        assertFalse(clean.contains("abc123"))
        assertFalse(clean.contains("xyz.123"))
    }

    private fun row(
        status: UploadStatus,
        workRequestedAtMs: Long = 1_000,
        heartbeatAtMs: Long = 1_000,
        startedAtMs: Long = heartbeatAtMs,
    ) = QueuedUpload(
        id = "q1",
        fileName = "clip.mp4",
        mimeType = "video/mp4",
        sizeBytes = 10,
        sourceApp = "test",
        status = status,
        workRequestedAtMs = workRequestedAtMs,
        startedAtMs = startedAtMs,
        heartbeatAtMs = heartbeatAtMs,
        createdAtMs = 1_000,
    )

    @Test
    fun `waiting row that never started is never swept`() {
        val decision = journalDecision(
            row(UploadStatus.QUEUED, workRequestedAtMs = 0),
            JournalWorkState.MISSING,
            localFileExists = true,
            nowMs = 10_000_000,
            processStart = true,
        )
        assertEquals(JournalAction.LEAVE, decision.action)
    }

    @Test
    fun `uploading row with live work is left alone`() {
        val decision = journalDecision(
            row(UploadStatus.UPLOADING),
            JournalWorkState.ACTIVE,
            localFileExists = true,
            nowMs = 10_000_000,
            processStart = true,
        )
        assertEquals(JournalAction.LEAVE, decision.action)
    }

    @Test
    fun `stuck uploading row with surviving file requeues`() {
        val decision = journalDecision(
            row(UploadStatus.UPLOADING),
            JournalWorkState.TERMINAL,
            localFileExists = true,
            nowMs = 1_000 + UPLOAD_JOURNAL_STALE_MS + 1,
        )
        assertEquals(JournalAction.REQUEUE_UPLOAD, decision.action)
        assertTrue(decision.reason.contains("recovered"))
    }

    @Test
    fun `stuck uploading row with missing file fails by name`() {
        val decision = journalDecision(
            row(UploadStatus.UPLOADING),
            JournalWorkState.MISSING,
            localFileExists = false,
            nowMs = 1_000 + UPLOAD_JOURNAL_STALE_MS + 1,
        )
        assertEquals(JournalAction.FAIL_INTERRUPTED, decision.action)
        assertTrue(decision.reason.contains("file is missing"))
    }

    @Test
    fun `extraction at process start is interrupted and retryable`() {
        val decision = journalDecision(
            row(UploadStatus.EXTRACTING),
            JournalWorkState.MISSING,
            localFileExists = false,
            nowMs = 2_000,
            processStart = true,
        )
        assertEquals(JournalAction.FAIL_INTERRUPTED, decision.action)
        assertTrue(decision.reason.contains("tap Upload"))
    }

    @Test
    fun `fresh extraction in same process is left alone`() {
        val decision = journalDecision(
            row(UploadStatus.EXTRACTING),
            JournalWorkState.MISSING,
            localFileExists = false,
            nowMs = 2_000,
            processStart = false,
        )
        assertEquals(JournalAction.LEAVE, decision.action)
    }

    @Test
    fun `queued started row with no worker requeues after threshold`() {
        val decision = journalDecision(
            row(UploadStatus.QUEUED),
            JournalWorkState.MISSING,
            localFileExists = true,
            nowMs = 1_000 + UPLOAD_JOURNAL_STALE_MS + 1,
        )
        assertEquals(JournalAction.REQUEUE_UPLOAD, decision.action)
    }

    @Test
    fun `queued row whose work never started requeues even when work looks active`() {
        // ENQUEUED-forever (foreground promotion refused / MIUI
        // deferral): workState ACTIVE but the worker never began —
        // past the stale window this is stuck, not active (1.0.86)
        val decision = journalDecision(
            row(UploadStatus.QUEUED, startedAtMs = 0),
            JournalWorkState.ACTIVE,
            localFileExists = true,
            nowMs = 1_000 + UPLOAD_JOURNAL_STALE_MS + 1,
        )
        assertEquals(JournalAction.REQUEUE_UPLOAD, decision.action)
    }

    @Test
    fun `fresh queued row with active work is left to start`() {
        val decision = journalDecision(
            row(UploadStatus.QUEUED, startedAtMs = 0),
            JournalWorkState.ACTIVE,
            localFileExists = true,
            nowMs = 2_000,
        )
        assertEquals(JournalAction.LEAVE, decision.action)
    }

    @Test
    fun `notification text names item hosts and reason without queries`() {
        val success = uploadSuccessNotificationText("Reel", listOf("terabox", "telegram"))
        assertEquals("Upload complete", success.title)
        assertTrue(success.body.contains("Reel"))
        assertTrue(success.body.contains("terabox, telegram"))

        val failure = uploadFailureNotificationText(
            "Reel",
            listOf("filemoon"),
            "HTTP 500 https://host.example/x?key=secret",
        )
        assertEquals("Upload failed", failure.title)
        assertTrue(failure.body.contains("filemoon"))
        assertFalse(failure.body.contains("secret"))
    }
}
