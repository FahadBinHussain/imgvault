package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.QueuedUpload
import com.imgvault.app.data.upload.UploadStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pre-download modal's gating (1.0.59): which rows Upload
 * extracts first, which rows show the link error, and which rows the
 * Upload button is on for. Pure logic on the row — the modal renders
 * these decisions, so the branches are pinned without Compose.
 */
class QueueModalGatingTest {

    private fun linkRow(status: UploadStatus) = QueuedUpload(
        id = "link-1",
        fileName = "https://www.instagram.com/reel/Df5TvNZIO8W/",
        mimeType = "text/plain",
        sizeBytes = 44,
        sourceApp = "Instagram",
        sourceText = "https://www.instagram.com/reel/Df5TvNZIO8W/",
        status = status,
    )

    private fun fileRow(status: UploadStatus) = QueuedUpload(
        id = "file-1",
        fileName = "clip.mp4",
        mimeType = "video/mp4",
        sizeBytes = 1024,
        sourceApp = "Files",
        localFileName = "clip.mp4",
        status = status,
    )

    @Test
    fun `fresh link row extracts before upload and can upload`() {
        val row = linkRow(UploadStatus.QUEUED)
        assertTrue(row.needsExtractionBeforeUpload())
        assertFalse(row.showsLinkError())
        assertTrue(row.canUploadFromModal())
    }

    @Test
    fun `failed link row shows the error and can retry from the modal`() {
        val row = linkRow(UploadStatus.FAILED)
        assertTrue(row.needsExtractionBeforeUpload())
        assertTrue(row.showsLinkError())
        assertTrue(row.canUploadFromModal())
    }

    @Test
    fun `extracting link row has no upload button`() {
        val row = linkRow(UploadStatus.EXTRACTING)
        assertFalse(row.needsExtractionBeforeUpload())
        assertFalse(row.showsLinkError())
        assertFalse(row.canUploadFromModal())
    }

    @Test
    fun `file rows never extract and always can upload`() {
        for (status in listOf(UploadStatus.QUEUED, UploadStatus.UPLOADING, UploadStatus.DONE, UploadStatus.FAILED)) {
            val row = fileRow(status)
            assertFalse(row.needsExtractionBeforeUpload())
            assertFalse(row.showsLinkError())
            assertTrue(row.canUploadFromModal())
        }
    }

    @Test
    fun `an extracted link row is a file row now`() {
        // Extraction fills localFileName, so isLinkOnly flips false —
        // the row uploads directly, with no second extraction.
        val row = linkRow(UploadStatus.QUEUED).copy(localFileName = "Df5TvNZIO8W.mp4")
        assertFalse(row.isLinkOnly)
        assertFalse(row.needsExtractionBeforeUpload())
        assertFalse(row.showsLinkError())
        assertTrue(row.canUploadFromModal())
    }

    @Test
    fun `save as link needs a url in the shared text`() {
        assertTrue(linkRow(UploadStatus.QUEUED).canSaveAsLink())
        // the rescue path: extraction already failed
        assertTrue(linkRow(UploadStatus.FAILED).canSaveAsLink())
        // caption + URL still saves
        assertTrue(
            linkRow(UploadStatus.QUEUED)
                .copy(sourceText = "look at this https://example.com/post please")
                .canSaveAsLink(),
        )
        assertFalse(
            linkRow(UploadStatus.QUEUED).copy(sourceText = "just some text").canSaveAsLink(),
        )
        assertFalse(linkRow(UploadStatus.EXTRACTING).canSaveAsLink())
        assertFalse(fileRow(UploadStatus.QUEUED).canSaveAsLink())
    }
}
