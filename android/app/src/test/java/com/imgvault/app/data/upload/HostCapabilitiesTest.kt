package com.imgvault.app.data.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the one generalized capability list (1.0.67): derived from
 * the catalog, so Pixvid is image-only (its uploader takes images),
 * uDrop has no image leg, Filemoon is video-only, ImgBB image-only,
 * TeraBox/Telegram take everything.
 */
class HostCapabilitiesTest {

    @Test
    fun `capability sets match the uploaders`() {
        assertEquals(
            setOf(UploadKind.IMAGE, UploadKind.VIDEO, UploadKind.AUDIO, UploadKind.SCENE),
            hostCapabilities(UploadDestination.TERABOX),
        )
        assertEquals(
            setOf(UploadKind.IMAGE, UploadKind.VIDEO, UploadKind.AUDIO, UploadKind.SCENE),
            hostCapabilities(UploadDestination.TELEGRAM),
        )
        assertEquals(setOf(UploadKind.IMAGE), hostCapabilities(UploadDestination.IMGBB))
        assertEquals(setOf(UploadKind.IMAGE), hostCapabilities(UploadDestination.PIXVID))
        assertEquals(setOf(UploadKind.VIDEO), hostCapabilities(UploadDestination.FILEMOON))
        assertEquals(
            setOf(UploadKind.VIDEO, UploadKind.AUDIO, UploadKind.SCENE),
            hostCapabilities(UploadDestination.UDROP),
        )
    }

    @Test
    fun `unknown kind greys nothing, other files only document hosts`() {
        for (destination in DESTINATION_SHEET_ORDER) {
            assertTrue(hostSupportsKind(destination, UploadKind.UNKNOWN))
            assertNull(unsupportedKindReason(destination, UploadKind.UNKNOWN))
        }
        assertTrue(hostSupportsKind(UploadDestination.TERABOX, UploadKind.OTHER))
        assertTrue(hostSupportsKind(UploadDestination.TELEGRAM, UploadKind.OTHER))
        assertFalse(hostSupportsKind(UploadDestination.FILEMOON, UploadKind.OTHER))
        assertFalse(hostSupportsKind(UploadDestination.IMGBB, UploadKind.OTHER))
    }

    @Test
    fun `kind detection reads mime first, name second`() {
        assertEquals(UploadKind.IMAGE, uploadKindOf("image/png", "x.bin"))
        assertEquals(UploadKind.VIDEO, uploadKindOf("video/mp4", "x"))
        assertEquals(UploadKind.AUDIO, uploadKindOf("audio/mpeg", "x"))
        assertEquals(UploadKind.SCENE, uploadKindOf("model/gltf-binary", "x"))
        assertEquals(UploadKind.SCENE, uploadKindOf("", "scene.spz"))
        assertEquals(UploadKind.IMAGE, uploadKindOf("", "photo.HEIC"))
        assertEquals(UploadKind.VIDEO, uploadKindOf("application/octet-stream", "clip.mkv"))
        assertEquals(UploadKind.AUDIO, uploadKindOf("", "song.flac"))
        assertEquals(UploadKind.OTHER, uploadKindOf("application/pdf", "doc.pdf"))
        assertEquals(UploadKind.OTHER, uploadKindOf("", ""))
    }

    @Test
    fun `greyed reasons name the capability and the item`() {
        assertEquals(
            "Image only · can't take this video",
            unsupportedKindReason(UploadDestination.IMGBB, UploadKind.VIDEO),
        )
        assertEquals(
            "Video only · can't take this image",
            unsupportedKindReason(UploadDestination.FILEMOON, UploadKind.IMAGE),
        )
        assertEquals(
            "Video · Audio · 3D · can't take this image",
            unsupportedKindReason(UploadDestination.UDROP, UploadKind.IMAGE),
        )
        assertNull(unsupportedKindReason(UploadDestination.TERABOX, UploadKind.SCENE))
    }
}
