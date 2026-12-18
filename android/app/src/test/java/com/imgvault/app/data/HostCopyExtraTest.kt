package com.imgvault.app.data

import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadedHostCopy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity #7/#14: extra_metadata carries EVERY landed host copy as
 * one real JSON object (the old hand-built string repeated the
 * imageHosts/videoHosts keys, which a JSON reader collapses), and
 * a repaired copy merges in without losing the others.
 */
class HostCopyExtraTest {

    private fun videoCopies() = listOf(
        UploadedHostCopy(
            destination = UploadDestination.TERABOX,
            watchUrl = "https://www.terabox.com/main?path=/x",
            directUrl = "https://dm-d.terabox.com/file/abc",
            fileId = "9182736450",
            teraboxPath = "/ImgVault/clip.mp4",
            teraboxFsId = "9182736450",
        ),
        UploadedHostCopy(
            destination = UploadDestination.TELEGRAM,
            watchUrl = "https://t.me/c/123/4821",
            fileId = "tg-file",
            messageId = 4821,
        ),
        UploadedHostCopy(
            destination = UploadDestination.FILEMOON,
            watchUrl = "https://filemoon.example/d/abc",
            directUrl = "https://filemoon.example/v/abc.mp4",
            fileId = "fmcode",
        ),
        UploadedHostCopy(
            destination = UploadDestination.UDROP,
            watchUrl = "https://udrop.link/abc",
            directUrl = "https://udrop.link/d/abc.mp4",
            deleteUrl = "https://udrop.link/delete/abc",
            fileId = "ud1",
        ),
    )

    @Test
    fun `every landed copy nests under videoHosts with its ids`() {
        val extra = GalleryRepository.buildUploadedExtra(
            copies = videoCopies(),
            isAudio = false,
            ridesVideoHosts = true,
            kind = "video",
            fileName = "clip.mp4",
            thumbUrl = "",
        )
        val hosts = extra["videoHosts"].asJsonObjectOrEmpty()
        assertEquals(
            setOf("terabox", "telegram", "filemoon", "udrop"),
            hosts.keys,
        )
        assertEquals(
            "fmcode",
            hosts["filemoon"].asJsonObjectOrEmpty()["fileId"].asTextOrEmpty(),
        )
        assertEquals(
            "ud1",
            hosts["udrop"].asJsonObjectOrEmpty()["fileId"].asTextOrEmpty(),
        )
        assertEquals(
            "https://udrop.link/delete/abc",
            hosts["udrop"].asJsonObjectOrEmpty()["deleteUrl"].asTextOrEmpty(),
        )
        assertEquals(
            "4821",
            hosts["telegram"].asJsonObjectOrEmpty()["messageId"].asTextOrEmpty(),
        )
        // top-level aliases ride along for the extension readers
        assertEquals("/ImgVault/clip.mp4", extra["teraboxPath"].asTextOrEmpty())
        assertEquals("fmcode", extra["filemoonFileId"].asTextOrEmpty())
        assertEquals("ud1", extra["udropFileId"].asTextOrEmpty())
        // and the whole thing is one valid JSON object, no dup keys
        val reparsed = Json.parseToJsonElement(extra.toString()).jsonObject
        assertEquals(
            4,
            reparsed["videoHosts"].asJsonObjectOrEmpty().size,
        )
    }

    @Test
    fun `image copies nest under imageHosts including telegram documents`() {
        val extra = GalleryRepository.buildUploadedExtra(
            copies = listOf(
                UploadedHostCopy(
                    destination = UploadDestination.PIXVID,
                    url = "https://pixvid.org/i/abc",
                    displayUrl = "https://pixvid.org/abc.jpg",
                    deleteUrl = "https://pixvid.org/delete/abc",
                ),
                UploadedHostCopy(
                    destination = UploadDestination.IMGBB,
                    url = "https://i.ibb.co/abc/photo.jpg",
                    displayUrl = "https://i.ibb.co/abc/photo.jpg",
                    thumbUrl = "https://i.ibb.co/abc/thumb.jpg",
                    deleteUrl = "https://ibb.co/delete/abc",
                ),
                UploadedHostCopy(
                    destination = UploadDestination.TELEGRAM,
                    watchUrl = "https://t.me/c/123/99",
                    fileId = "tg-img",
                    messageId = 99,
                ),
            ),
            isAudio = false,
            ridesVideoHosts = false,
            kind = "image",
            fileName = "photo.jpg",
            thumbUrl = "",
        )
        val hosts = extra["imageHosts"].asJsonObjectOrEmpty()
        assertEquals(setOf("pixvid", "imgbb", "telegram"), hosts.keys)
        assertEquals(
            "tg-img",
            hosts["telegram"].asJsonObjectOrEmpty()["fileId"].asTextOrEmpty(),
        )
    }

    @Test
    fun `sceneFiles carries every landed scene host`() {
        val extra = GalleryRepository.buildUploadedExtra(
            copies = listOf(
                UploadedHostCopy(
                    destination = UploadDestination.UDROP,
                    watchUrl = "https://udrop.link/room",
                    directUrl = "https://udrop.link/room.spz",
                    fileId = "u1",
                    sceneSpzUrl = "https://udrop.link/room.spz",
                    sceneTextureUrl = "https://udrop.link/texture.webp",
                    sceneSpzFileId = "u1",
                    sceneTextureFileId = "u2",
                ),
                UploadedHostCopy(
                    destination = UploadDestination.TELEGRAM,
                    watchUrl = "https://t.me/c/123/9",
                    fileId = "tg1",
                    messageId = 9,
                    sceneSpzUrl = "https://t.me/c/123/9",
                    sceneTextureUrl = "https://t.me/c/123/10",
                    sceneSpzFileId = "tg1",
                    sceneSpzMessageId = 9,
                    sceneTextureFileId = "tg2",
                    sceneTextureMessageId = 10,
                ),
            ),
            isAudio = false,
            ridesVideoHosts = true,
            kind = "scene",
            fileName = "room.spz",
            thumbUrl = "",
        )
        val sceneFiles = extra["sceneFiles"].asJsonObjectOrEmpty()
        assertEquals("udrop", sceneFiles["host"].asTextOrEmpty())
        assertTrue(sceneFiles.containsKey("udrop"))
        assertTrue(sceneFiles.containsKey("telegram"))
        assertEquals(
            "tg1",
            sceneFiles["telegram"].asJsonObjectOrEmpty()["spz"]
                .asJsonObjectOrEmpty()["fileId"].asTextOrEmpty(),
        )
        assertEquals(
            "u2",
            sceneFiles["udrop"].asJsonObjectOrEmpty()["texture"]
                .asJsonObjectOrEmpty()["fileId"].asTextOrEmpty(),
        )
    }

    @Test
    fun `merging a repaired copy preserves the other hosts and source`() {
        val current = MediaItem(
            id = "v1",
            kind = "video",
            isVideo = true,
            fileName = "clip.mp4",
            extra = Json.parseToJsonElement(
                """{"source":"extension-share","customKey":"keep-me",
                   "videoHosts":{"terabox":{"watchUrl":"https://www.terabox.com/main?path=/x"}}}""",
            ).jsonObject,
        )
        val merged = GalleryRepository.mergeHostCopyExtra(
            current,
            UploadedHostCopy(
                destination = UploadDestination.FILEMOON,
                watchUrl = "https://filemoon.example/d/abc",
                directUrl = "https://filemoon.example/v/abc.mp4",
                fileId = "fmcode",
            ),
        )
        assertEquals("extension-share", merged["source"].asTextOrEmpty())
        assertEquals("keep-me", merged["customKey"].asTextOrEmpty())
        val hosts = merged["videoHosts"].asJsonObjectOrEmpty()
        assertEquals(setOf("terabox", "filemoon"), hosts.keys)
        assertEquals("fmcode", merged["filemoonFileId"].asTextOrEmpty())
    }
}
