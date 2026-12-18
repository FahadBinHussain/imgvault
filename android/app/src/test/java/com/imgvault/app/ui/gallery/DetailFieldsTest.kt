package com.imgvault.app.ui.gallery

import com.imgvault.app.data.model.MediaItem
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the detail field mapping (1.0.67): the extension registry's
 * field set per kind, real values only, "Not stored" where the row
 * keeps the line, missing hosts as Missing rows.
 */
class DetailFieldsTest {

    private fun extra(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    private val video = MediaItem(
        id = "item-1",
        kind = "video",
        isVideo = true,
        pageTitle = "How humans are meant to experience life",
        description = "A slow morning",
        tags = listOf("field", "reel"),
        fileName = "Df5TvNZIO8W.mp4",
        fileSize = 39_214_083L,
        width = 1080,
        height = 1920,
        duration = "23.4",
        fileType = "video/mp4",
        fileTypeSource = "Detected from file",
        creationDate = "2026-12-17T14:14:00Z",
        creationDateSource = "From file metadata",
        internalAddedTimestamp = "2026-12-17T14:21:00Z",
        sourcePageUrl = "https://www.instagram.com/reel/Df5TvNZIO8W/",
        sourceImageUrl = "https://scontent.cdninstagram.com/poster.jpg",
        sha256 = "a94f8c",
        extra = extra(
            """{
              "teraboxPath": "/ImgVault/2026-12/Df5TvNZIO8W.mp4",
              "teraboxFsId": "9182736450",
              "videoHosts": {
                "terabox": {"watchUrl": "https://www.terabox.com/main?path=/x", "directUrl": "https://dm-d.terabox.com/file/abc?fid=1-2-9182736450"},
                "telegram": {"url": "https://t.me/c/123/4821", "messageId": "4821"},
                "udrop": {"watchUrl": "https://udrop.link/df5t", "directUrl": "https://udrop.link/d/df5t.mp4"}
              }
            }""",
        ),
    )

    @Test
    fun `video host copies show stored detail and the missing host`() {
        val copies = detailHostCopies(video)
        assertEquals(listOf("terabox", "telegram", "filemoon", "udrop"), copies.map { it.key })

        val terabox = copies[0]
        assertTrue(terabox.stored)
        assertEquals("Stored · /ImgVault/2026-12/Df5TvNZIO8W.mp4", terabox.statusLine)
        assertEquals("fs_id 9182736450 · watch + direct link", terabox.detailLine)
        assertTrue(terabox.downloadUrl.contains("dm-d.terabox.com"))

        val telegram = copies[1]
        assertTrue(telegram.stored)
        assertEquals("Stored · message 4821", telegram.statusLine)
        // a t.me post page is not a downloadable file
        assertEquals("", telegram.downloadUrl)

        val filemoon = copies[2]
        assertEquals(false, filemoon.stored)
        assertEquals("Missing · no copy on this host", filemoon.statusLine)
        // parity #14: with no credentials configured the Missing row
        // names why Retry is not offered instead of a bare placeholder
        assertEquals("No Filemoon API key in Settings", filemoon.detailLine)
        assertEquals(false, filemoon.retryEligible)
    }

    @Test
    fun `image host copies ride the image hosts`() {
        val image = MediaItem(
            id = "img-1",
            kind = "image",
            fileName = "photo.jpg",
            pixvidUrl = "https://pixvid.org/i/abc",
            imgbbUrl = "https://i.ibb.co/abc/photo.jpg",
        )
        val copies = detailHostCopies(image)
        assertEquals(listOf("pixvid", "imgbb", "terabox", "telegram"), copies.map { it.key })
        assertTrue(copies[0].stored)
        assertTrue(copies[1].stored)
        assertEquals(false, copies[2].stored)
        assertEquals(
            "No TeraBox session in Settings — log in first",
            copies[2].detailLine,
        )
    }

    @Test
    fun `link items have no host copies and a link source card`() {
        val link = MediaItem(
            id = "link-1",
            kind = "link",
            isLink = true,
            linkUrl = "https://example.com/story",
            linkPreviewImageUrl = "https://example.com/og.jpg",
            faviconUrl = "https://example.com/favicon.ico",
            lastVisitedAt = "2026-12-16T10:00:00Z",
        )
        assertEquals(emptyList<HostCopyRow>(), detailHostCopies(link))
        val rows = detailSourceRows(link)
        assertEquals(listOf("Link", "Preview image", "Favicon", "Last visited"), rows.map { it.label })
        assertEquals("https://example.com/story", rows[0].openUrl)
    }

    @Test
    fun `scene rows carry spz texture and config`() {
        val scene = MediaItem(
            id = "scene-1",
            kind = "scene",
            fileName = "room.spz",
            spzUrl = "https://udrop.link/room.spz",
            spzFileSize = 5_000_000L,
            textureUrl = "https://udrop.link/room.png",
            configJson = """{"scale":1}""",
        )
        val rows = detailFileRows(scene)
        assertEquals("Scene file (.spz)", rows[0].label)
        assertEquals("4.8 MB", rows[0].note)
        assertEquals("Texture", rows[1].label)
        assertEquals("Stored", rows[2].value)
    }

    @Test
    fun `file and technical rows are honest about missing values`() {
        val fileRows = detailFileRows(video).associateBy { it.label }
        assertEquals("37.4 MB", fileRows.getValue("Size").value)
        assertEquals("39,214,083 bytes", fileRows.getValue("Size").note)
        assertEquals("1080 × 1920 · portrait", fileRows.getValue("Dimensions").value)
        assertEquals("23.4 seconds", fileRows.getValue("Duration").value)
        assertEquals("Detected from file", fileRows.getValue("Type").note)

        val technical = detailTechnicalRows(video).associateBy { it.label }
        assertEquals("a94f8c", technical.getValue("SHA-256").value)
        assertEquals("Not stored", technical.getValue("pHash").value)
        assertEquals("None stored", technical.getValue("EXIF").value)
        assertEquals("Not vaulted", technical.getValue("Vault").value)
        assertEquals("Not generated", technical.getValue("AI metadata").value)
        assertEquals("video", technical.getValue("Kind").value)
    }

    @Test
    fun `dates format in zone and unparseable stamps stay as stored`() {
        val dhaka = ZoneId.of("Asia/Dhaka")
        assertEquals(
            "Dec 17, 2026 · 8:21 PM",
            formatDetailDate("2026-12-17T14:21:00Z", dhaka),
        )
        assertEquals(
            "Added Thu, Dec 17 · 8:21 PM",
            formatAddedLine("2026-12-17T14:21:00Z", dhaka),
        )
        assertEquals("Not stored", formatDetailDate(""))
        assertEquals("sometime last week", formatDetailDate("sometime last week", dhaka))
    }

    @Test
    fun `chips carry kind format size dimensions duration source`() {
        assertEquals(
            listOf("Video", "MP4", "37.4 MB", "1080 × 1920", "23s", "from instagram.com"),
            detailChips(video),
        )
    }

    @Test
    fun `scene host copies list the 3d hosts with missing rows`() {
        val scene = MediaItem(
            id = "scene-2",
            kind = "scene",
            fileName = "room.spz",
            spzUrl = "https://udrop.link/room.spz",
            spzFileSize = 5_000_000L,
            textureUrl = "https://udrop.link/texture.webp",
            extra = extra(
                """{"sceneFiles":{"host":"udrop",
                   "udrop":{"spz":{"fileId":"u1","filename":"room.spz"},
                            "texture":{"fileId":"u2","filename":"texture.webp"}}}}""",
            ),
        )
        val copies = detailHostCopies(scene)
        assertEquals(listOf("udrop", "terabox", "telegram"), copies.map { it.key })
        assertTrue(copies[0].stored)
        assertEquals(false, copies[1].stored)
        assertEquals(false, copies[2].stored)
    }
}
