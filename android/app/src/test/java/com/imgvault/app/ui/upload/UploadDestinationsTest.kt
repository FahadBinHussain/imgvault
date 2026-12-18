package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.UploadDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the destination sheet's host list (1.0.67): EVERY host always,
 * in the mockup's order, driven by the one generalized capability
 * list — a host that cannot take the shared item's kind is greyed
 * out automatically with the reason named, never hidden; a blank
 * key and an over-cap file grey the same way. Pure logic, no
 * Compose — the sheet renders this list.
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

    private val sheetOrder = listOf(
        "TeraBox", "Telegram", "Filemoon", "uDrop", "Pixvid", "ImgBB",
    )

    @Test
    fun `every kind lists every host in sheet order`() {
        assertEquals(sheetOrder, allConfigured(isVideo = false, isImage = true).map { it.label })
        assertEquals(sheetOrder, allConfigured(isVideo = true, isImage = false).map { it.label })
        assertEquals(sheetOrder, allConfigured(isVideo = false, isImage = false).map { it.label })
    }

    @Test
    fun `an image greys filemoon and udrop, keeps the image hosts`() {
        val options = destinationsForKind(
            isVideo = false, isImage = true,
            hasPixvidKey = true, hasImgbbKey = true,
            hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = true,
            fileName = "photo.jpg", mimeType = "image/jpeg",
        )
        val byDestination = options.associateBy { it.destination }
        // Pixvid is an IMAGE host (code reality) — enabled for images
        assertEquals(true, byDestination.getValue(UploadDestination.PIXVID).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.IMGBB).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.TERABOX).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.TELEGRAM).enabled)
        val filemoon = byDestination.getValue(UploadDestination.FILEMOON)
        assertEquals(false, filemoon.enabled)
        assertEquals(false, filemoon.kindSupported)
        assertEquals("Video only · can't take this image", filemoon.disabledReason)
        val udrop = byDestination.getValue(UploadDestination.UDROP)
        assertEquals(false, udrop.enabled)
        assertEquals("Video · Audio · 3D · can't take this image", udrop.disabledReason)
    }

    @Test
    fun `a video greys imgbb and pixvid automatically`() {
        // his example Dec 18: share a video, ImgBB greys out by itself
        val options = destinationsForKind(
            isVideo = true, isImage = false,
            hasPixvidKey = true, hasImgbbKey = true,
            hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = true,
            fileName = "clip.mp4", mimeType = "video/mp4",
        )
        val byDestination = options.associateBy { it.destination }
        val imgbb = byDestination.getValue(UploadDestination.IMGBB)
        assertEquals(false, imgbb.enabled)
        assertEquals("Image only · can't take this video", imgbb.disabledReason)
        val pixvid = byDestination.getValue(UploadDestination.PIXVID)
        assertEquals(false, pixvid.enabled)
        assertEquals("Image only · can't take this video", pixvid.disabledReason)
        for (destination in listOf(
            UploadDestination.TERABOX, UploadDestination.TELEGRAM,
            UploadDestination.FILEMOON, UploadDestination.UDROP,
        )) {
            assertEquals(true, byDestination.getValue(destination).enabled)
        }
    }

    @Test
    fun `audio greys the image and video-only hosts`() {
        val options = destinationsForKind(
            isVideo = false, isImage = false,
            hasPixvidKey = true, hasImgbbKey = true,
            hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = true,
            fileName = "song.mp3", mimeType = "audio/mpeg",
        )
        val byDestination = options.associateBy { it.destination }
        assertEquals(true, byDestination.getValue(UploadDestination.UDROP).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.TERABOX).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.TELEGRAM).enabled)
        assertEquals(false, byDestination.getValue(UploadDestination.FILEMOON).enabled)
        assertEquals(false, byDestination.getValue(UploadDestination.IMGBB).enabled)
        assertEquals(false, byDestination.getValue(UploadDestination.PIXVID).enabled)
    }

    @Test
    fun `a 3d file greys everything but the 3d hosts`() {
        val options = destinationsForKind(
            isVideo = false, isImage = false,
            hasPixvidKey = true, hasImgbbKey = true,
            hasFilemoonKey = true, hasUdropKeys = true, hasTelegramToken = true,
            fileName = "scene.spz", mimeType = "application/octet-stream",
        )
        val byDestination = options.associateBy { it.destination }
        assertEquals(true, byDestination.getValue(UploadDestination.UDROP).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.TERABOX).enabled)
        assertEquals(true, byDestination.getValue(UploadDestination.TELEGRAM).enabled)
        assertEquals(false, byDestination.getValue(UploadDestination.FILEMOON).enabled)
        assertEquals(false, byDestination.getValue(UploadDestination.IMGBB).enabled)
    }

    @Test
    fun `capability lines name what each host takes`() {
        val options = allConfigured(isVideo = true, isImage = false)
        val lines = options.associate { it.destination to it.capabilityLine }
        assertEquals("Image · Video · Audio · 3D", lines[UploadDestination.TERABOX])
        assertEquals("Image · Video · Audio · 3D", lines[UploadDestination.TELEGRAM])
        assertEquals("Video", lines[UploadDestination.FILEMOON])
        assertEquals("Video · Audio · 3D", lines[UploadDestination.UDROP])
        assertEquals("Image", lines[UploadDestination.PIXVID])
        assertEquals("Image", lines[UploadDestination.IMGBB])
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
    fun `unknown kind offers every host in order, nothing greyed on kind`() {
        val options = allConfiguredUnknownKind()
        assertEquals(sheetOrder, options.map { it.label })
        // No file yet means no kind, no size and no mime to partition
        // on — no host is greyed before the download.
        assertEquals(listOf(null, null, null, null, null, null), options.map { it.disabledReason })
        assertEquals(listOf(true, true, true, true, true, true), options.map { it.enabled })
        assertEquals(listOf(true, true, true, true, true, true), options.map { it.kindSupported })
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
    fun `kind-supported hosts enabled when every key is set`() {
        val options = allConfigured(isVideo = true, isImage = false)
        assertEquals(
            listOf(
                UploadDestination.TERABOX, UploadDestination.TELEGRAM,
                UploadDestination.FILEMOON, UploadDestination.UDROP,
                UploadDestination.PIXVID, UploadDestination.IMGBB,
            ),
            options.map { it.destination },
        )
        // a video: the four video hosts enabled, the image-only two greyed
        assertEquals(
            listOf(true, true, true, true, false, false),
            options.map { it.enabled },
        )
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
