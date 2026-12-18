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

    @Test
    fun `audio eligibility greys image and video-only hosts`() {
        assertTrue(hostSupportsKind(UploadDestination.UDROP, UploadKind.AUDIO))
        assertTrue(hostSupportsKind(UploadDestination.TERABOX, UploadKind.AUDIO))
        assertTrue(hostSupportsKind(UploadDestination.TELEGRAM, UploadKind.AUDIO))
        assertFalse(hostSupportsKind(UploadDestination.FILEMOON, UploadKind.AUDIO))
        assertFalse(hostSupportsKind(UploadDestination.IMGBB, UploadKind.AUDIO))
        assertFalse(hostSupportsKind(UploadDestination.PIXVID, UploadKind.AUDIO))
        assertEquals(
            "Video only · can't take this audio file",
            unsupportedKindReason(UploadDestination.FILEMOON, UploadKind.AUDIO),
        )
    }

    @Test
    fun `scene eligibility is udrop terabox telegram only`() {
        assertTrue(hostSupportsKind(UploadDestination.UDROP, UploadKind.SCENE))
        assertTrue(hostSupportsKind(UploadDestination.TERABOX, UploadKind.SCENE))
        assertTrue(hostSupportsKind(UploadDestination.TELEGRAM, UploadKind.SCENE))
        assertFalse(hostSupportsKind(UploadDestination.FILEMOON, UploadKind.SCENE))
        assertFalse(hostSupportsKind(UploadDestination.IMGBB, UploadKind.SCENE))
        assertFalse(hostSupportsKind(UploadDestination.PIXVID, UploadKind.SCENE))
    }

    @Test
    fun `scene bundle classification needs one spz and only bundle parts`() {
        assertEquals(
            SceneBundleParts("room.spz", "room.webp", "room.json"),
            classifySceneBundle(listOf("room.json", "room.spz", "room.webp")),
        )
        assertEquals(
            SceneBundleParts("room.spz", "room.webp", ""),
            classifySceneBundle(listOf("room.spz", "room.webp")),
        )
        assertEquals(null, classifySceneBundle(listOf("room.spz")))
        assertEquals(null, classifySceneBundle(listOf("room.webp", "room.json")))
        assertEquals(null, classifySceneBundle(listOf("a.spz", "b.spz")))
        assertEquals(null, classifySceneBundle(listOf("room.spz", "photo.jpg")))
        assertEquals(null, classifySceneBundle(listOf("room.spz", "room.webp", "room.json", "x.json")))
    }

    @Test
    fun `audio kind detection covers the shared extension list`() {
        for (name in listOf("s.mp3", "s.m4a", "s.m4b", "s.opus", "s.oga", "s.weba", "s.aiff")) {
            assertEquals(name, UploadKind.AUDIO, uploadKindOf("", name))
        }
        // webm stays video by name — the mime has to decide
        assertEquals(UploadKind.VIDEO, uploadKindOf("", "clip.webm"))
        assertEquals(UploadKind.AUDIO, uploadKindOf("audio/webm", "clip.webm"))
    }
}
