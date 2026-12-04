package com.imgvault.app.ui.upload

import com.imgvault.app.data.upload.UploadDestination
import org.junit.Assert.assertEquals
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
}
