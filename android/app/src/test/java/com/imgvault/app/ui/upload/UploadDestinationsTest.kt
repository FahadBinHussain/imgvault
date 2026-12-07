package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.UploadDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the queue modal's host list per kind — the extension's catalog
 * lists (images pixvid/imgbb/telegram, videos filemoon/udrop/terabox/
 * telegram), with a blank key showing disabled + its reason, never
 * hidden. Pure logic, no Compose — the modal renders this list.
 */
class UploadDestinationsTest {

    private fun allConfigured(isVideo: Boolean, isImage: Boolean) =
        destinationsForKind(
            isVideo = isVideo,
            isImage = isImage,
            hasPixvidKey = true,
            hasImgbbKey = true,
            hasFilemoonKey = true,
            hasUdropKeys = true,
            hasTelegramToken = true,
        )

    @Test
    fun `images offer imgbb pixvid terabox telegram in order`() {
        val labels = allConfigured(isVideo = false, isImage = true).map { it.label }
        assertEquals(listOf("ImgBB", "Pixvid", "TeraBox", "Telegram"), labels)
    }

    @Test
    fun `videos offer filemoon udrop terabox telegram in order`() {
        val labels = allConfigured(isVideo = true, isImage = false).map { it.label }
        assertEquals(listOf("Filemoon", "uDrop", "TeraBox", "Telegram"), labels)
    }

    @Test
    fun `other kinds offer only terabox and telegram`() {
        val labels = allConfigured(isVideo = false, isImage = false).map { it.label }
        assertEquals(listOf("TeraBox", "Telegram"), labels)
    }

    // --- unknown kind: a shared link with no file yet (1.0.59) ---

    private fun allConfiguredUnknownKind() =
        destinationsForKind(
            isVideo = false, isImage = false,
            hasPixvidKey = true, hasImgbbKey = true,
            hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = true,
            unknownKind = true,
        )

    @Test
    fun `unknown kind offers every host in order`() {
        val options = allConfiguredUnknownKind()
        assertEquals(
            listOf("ImgBB", "Pixvid", "TeraBox", "Telegram", "Filemoon", "uDrop"),
            options.map { it.label },
        )
        // No file yet means no size and no mime to partition on — no
        // host is cap-rejected before the download.
        assertEquals(listOf(null, null, null, null, null, null), options.map { it.disabledReason })
        assertEquals(listOf(true, true, true, true, true, true), options.map { it.enabled })
    }

    @Test
    fun `unknown kind disables hosts with missing keys`() {
        val options = destinationsForKind(
            isVideo = false, isImage = false,
            hasPixvidKey = false, hasImgbbKey = false,
            hasFilemoonKey = false, hasUdropKeys = true, hasTelegramToken = true,
            unknownKind = true,
        )
        assertEquals("No ImgBB API key in Settings", options.first { it.destination == UploadDestination.IMGBB }.disabledReason)
        assertEquals("No Pixvid API key in Settings", options.first { it.destination == UploadDestination.PIXVID }.disabledReason)
        assertEquals("No Filemoon API key in Settings", options.first { it.destination == UploadDestination.FILEMOON }.disabledReason)
        assertEquals(true, options.first { it.destination == UploadDestination.TERABOX }.enabled)
        assertEquals(true, options.first { it.destination == UploadDestination.UDROP }.enabled)
        assertEquals(true, options.first { it.destination == UploadDestination.TELEGRAM }.enabled)
    }

    @Test
    fun `all hosts enabled when every key is set`() {
        val options = allConfigured(isVideo = true, isImage = false)
        assertEquals(
            listOf(UploadDestination.FILEMOON, UploadDestination.UDROP, UploadDestination.TERABOX, UploadDestination.TELEGRAM),
            options.map { it.destination },
        )
        assertEquals(listOf(null, null, null, null), options.map { it.disabledReason })
        assertEquals(listOf(true, true, true, true), options.map { it.enabled })
    }

    @Test
    fun `missing pixvid key disables pixvid with its reason`() {
        val options = destinationsForKind(
            isVideo = false, isImage = true,
            hasPixvidKey = false, hasImgbbKey = true,
            hasFilemoonKey = false, hasUdropKeys = false, hasTelegramToken = true,
        )
        val pixvid = options.first { it.destination == UploadDestination.PIXVID }
        assertEquals(false, pixvid.enabled)
        assertEquals("No Pixvid API key in Settings", pixvid.disabledReason)
        assertEquals(true, options.first { it.destination == UploadDestination.IMGBB }.enabled)
    }

    @Test
    fun `missing imgbb key disables imgbb with its reason`() {
        val options = destinationsForKind(
            isVideo = false, isImage = true,
            hasPixvidKey = true, hasImgbbKey = false,
            hasFilemoonKey = false, hasUdropKeys = false, hasTelegramToken = true,
        )
        val imgbb = options.first { it.destination == UploadDestination.IMGBB }
        assertEquals(false, imgbb.enabled)
        assertEquals("No ImgBB API key in Settings", imgbb.disabledReason)
    }

    @Test
    fun `missing filemoon key disables filemoon with its reason`() {
        val options = destinationsForKind(
            isVideo = true, isImage = false,
            hasPixvidKey = false, hasImgbbKey = false,
            hasFilemoonKey = false, hasUdropKeys = true, hasTelegramToken = true,
        )
        val filemoon = options.first { it.destination == UploadDestination.FILEMOON }
        assertEquals(false, filemoon.enabled)
        assertEquals("No Filemoon API key in Settings", filemoon.disabledReason)
        assertEquals(true, options.first { it.destination == UploadDestination.UDROP }.enabled)
    }

    @Test
    fun `missing udrop keys disables udrop with its reason`() {
        val options = destinationsForKind(
            isVideo = true, isImage = false,
            hasPixvidKey = false, hasImgbbKey = false,
            hasFilemoonKey = true, hasUdropKeys = false, hasTelegramToken = true,
        )
        val udrop = options.first { it.destination == UploadDestination.UDROP }
        assertEquals(false, udrop.enabled)
        assertEquals("No uDrop keys in Settings", udrop.disabledReason)
    }

    @Test
    fun `missing telegram token disables telegram with its reason`() {
        val options = destinationsForKind(
            isVideo = true, isImage = false,
            hasPixvidKey = false, hasImgbbKey = false,
            hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = false,
        )
        val telegram = options.first { it.destination == UploadDestination.TELEGRAM }
        assertEquals(false, telegram.enabled)
        assertEquals("No bot token in Settings", telegram.disabledReason)
    }

    @Test
    fun `terabox never needs a key`() {
        val options = destinationsForKind(
            isVideo = true, isImage = false,
            hasPixvidKey = false, hasImgbbKey = false,
            hasFilemoonKey = false, hasUdropKeys = false, hasTelegramToken = false,
        )
        val terabox = options.first { it.destination == UploadDestination.TERABOX }
        assertEquals(true, terabox.enabled)
        assertEquals(null, terabox.disabledReason)
    }

    // --- per-host caps in the modal (pre-upload partition) ---

    private fun allConfiguredWithFile(
        isVideo: Boolean,
        isImage: Boolean,
        sizeBytes: Long,
        fileName: String,
        mimeType: String,
    ) = destinationsForKind(
        isVideo = isVideo, isImage = isImage,
        hasPixvidKey = true, hasImgbbKey = true,
        hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = true,
        fileSizeBytes = sizeBytes, fileName = fileName, mimeType = mimeType,
    )

    @Test
    fun `over-20 MB non-mp4 disables telegram with the cap named`() {
        val options = allConfiguredWithFile(
            isVideo = true, isImage = false,
            sizeBytes = 25L * 1024 * 1024, fileName = "clip.mov", mimeType = "video/quicktime",
        )
        val telegram = options.first { it.destination == UploadDestination.TELEGRAM }
        assertEquals(false, telegram.enabled)
        assertEquals(
            "Telegram cannot take this file: 25.0 MB is over its 20.0 MB limit " +
                "(the Bot API reads files back through getFile, which stops at 20 MB; " +
                "mp4 videos are capped at 50 MB by sendVideo).",
            telegram.disabledReason,
        )
        assertEquals(true, options.first { it.destination == UploadDestination.TERABOX }.enabled)
    }

    @Test
    fun `25 MB mp4 keeps telegram enabled`() {
        val options = allConfiguredWithFile(
            isVideo = true, isImage = false,
            sizeBytes = 25L * 1024 * 1024, fileName = "clip.mp4", mimeType = "video/mp4",
        )
        val telegram = options.first { it.destination == UploadDestination.TELEGRAM }
        assertEquals(true, telegram.enabled)
        assertEquals(null, telegram.disabledReason)
    }

    @Test
    fun `over-32 MB image disables imgbb with the cap named`() {
        val options = allConfiguredWithFile(
            isVideo = false, isImage = true,
            sizeBytes = 33L * 1024 * 1024, fileName = "photo.png", mimeType = "image/png",
        )
        val imgbb = options.first { it.destination == UploadDestination.IMGBB }
        assertEquals(false, imgbb.enabled)
        assertTrue(imgbb.disabledReason.orEmpty().contains("32.0 MB"))
    }

    @Test
    fun `uncapped hosts stay enabled for a 900 MB file`() {
        val options = allConfiguredWithFile(
            isVideo = true, isImage = false,
            sizeBytes = 900L * 1024 * 1024, fileName = "big.mkv", mimeType = "video/x-matroska",
        )
        for (destination in listOf(UploadDestination.FILEMOON, UploadDestination.UDROP, UploadDestination.TERABOX)) {
            assertEquals(true, options.first { it.destination == destination }.enabled)
        }
    }

    @Test
    fun `a missing key still wins over the cap reason`() {
        val options = destinationsForKind(
            isVideo = true, isImage = false,
            hasPixvidKey = false, hasImgbbKey = false,
            hasFilemoonKey = false, hasUdropKeys = false, hasTelegramToken = false,
            fileSizeBytes = 25L * 1024 * 1024, fileName = "clip.mov", mimeType = "video/quicktime",
        )
        val telegram = options.first { it.destination == UploadDestination.TELEGRAM }
        assertEquals("No bot token in Settings", telegram.disabledReason)
    }
}
