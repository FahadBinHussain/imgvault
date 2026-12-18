package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.QueuedUpload
import com.imgvault.app.data.upload.UploadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Queue header counts + shared-link display (1.0.81). */
class QueueHeaderTest {

    private fun row(status: UploadStatus, sourceText: String = "") = QueuedUpload(
        id = "id-${status.name}-$sourceText",
        fileName = "f.mp4",
        mimeType = "video/mp4",
        sizeBytes = 10,
        sourceApp = "Instagram",
        sourceText = sourceText,
        status = status,
    )

    @Test
    fun `done rows are not counted as waiting`() {
        val items = List(18) { row(UploadStatus.DONE) }
        assertEquals("All uploaded", queueHeaderSubtitle(items))
    }

    @Test
    fun `waiting active and failed counted separately`() {
        val items = listOf(
            row(UploadStatus.QUEUED),
            row(UploadStatus.QUEUED),
            row(UploadStatus.UPLOADING),
            row(UploadStatus.FAILED),
            row(UploadStatus.DONE),
        )
        assertEquals("2 waiting · 1 uploading · 1 failed", queueHeaderSubtitle(items))
    }

    @Test
    fun `empty queue says nothing waiting`() {
        assertEquals("Nothing waiting", queueHeaderSubtitle(emptyList()))
    }

    @Test
    fun `shared link comes from stored source text`() {
        val item = row(
            UploadStatus.DONE,
            sourceText = "check this https://www.instagram.com/reel/DaBcDeFgHiJ/ wow",
        )
        assertEquals(
            "https://www.instagram.com/reel/DaBcDeFgHiJ/",
            queueSharedLink(item),
        )
    }

    @Test
    fun `direct file share shows no link`() {
        assertNull(queueSharedLink(row(UploadStatus.DONE)))
        assertNull(queueSharedLink(row(UploadStatus.DONE, sourceText = "a caption, no link")))
    }

    @Test
    fun `middle truncate keeps host and tail`() {
        val url = "https://www.instagram.com/reel/DaBcDeFgHiJkLmNoPqRsTuVwXyZ0123456789/"
        val shown = middleTruncate(url)
        assertTrue(shown.length <= 52)
        assertTrue(shown.startsWith("https://www.instagram"))
        assertTrue(shown.contains("…"))
        assertEquals("short", middleTruncate("short"))
    }
}
