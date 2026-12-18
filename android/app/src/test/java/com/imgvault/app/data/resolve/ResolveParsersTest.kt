package com.imgvault.app.data.resolve

import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.upload.TelegramFileProbe
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.parseFilemoonListPage
import com.imgvault.app.data.upload.parseTelegramChannelPage
import com.imgvault.app.data.upload.parseTelegramGetFileProbe
import com.imgvault.app.data.upload.parseUdropFolderListing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Parity #15: listing parsers throw loudly, never truncate silently. */
class ResolveParsersTest {

    @Test
    fun `udrop listing parses files folders and drops trash`() {
        val (files, folders) = parseUdropFolderListing(
            """
            {"_status":"success","data":{
              "files":[
                {"file_id":11,"short_url":"https://www.udrop.com/file/abc",
                 "name":"clip.mp4","size":1234,"status":"active"},
                {"file_id":12,"short_url":"https://www.udrop.com/file/gone",
                 "name":"trash.mp4","status":"trash"}
              ],
              "folders":[{"id":7,"name":"Scenes"}]
            }}
            """.trimIndent(),
            "root",
        )
        assertEquals(1, files.size)
        assertEquals("11", files[0].fileId)
        assertEquals("abc", files[0].code)
        assertEquals(1234L, files[0].sizeBytes)
        assertEquals(1, folders.size)
        assertEquals("Scenes", folders[0].name)
    }

    @Test
    fun `udrop listing failure throws with the server message`() {
        try {
            parseUdropFolderListing(
                """{"_status":"error","response":"bad keys"}""", "root",
            )
            fail("expected ImgVaultException")
        } catch (error: ImgVaultException) {
            assertTrue(error.message.orEmpty().contains("bad keys"))
        }
    }

    @Test
    fun `filemoon list page reads results total and files`() {
        val page = parseFilemoonListPage(
            """
            {"status":200,"result":{"results_total":250,"files":[
              {"file_code":"abc123","file_title":"clip.mp4","file_size":999}
            ]}}
            """.trimIndent(),
        )
        assertEquals(250, page.reportedTotal)
        assertEquals("abc123", page.files[0].filecode)
        assertEquals(999L, page.files[0].sizeBytes)
    }

    @Test
    fun `filemoon list failure throws`() {
        try {
            parseFilemoonListPage("""{"status":403,"msg":"bad key"}""")
            fail("expected ImgVaultException")
        } catch (error: ImgVaultException) {
            assertTrue(error.message.orEmpty().contains("bad key"))
        }
    }

    @Test
    fun `telegram channel page separates media from service posts`() {
        val html = """
            <div data-post="vaultchan/10" class="tgme_widget_message">
              <div class="tgme_widget_message_photo_wrap"></div>
            </div>
            <div data-post="vaultchan/11" class="tgme_widget_message">
              <div class="tgme_widget_message_service">channel created</div>
            </div>
            <div data-post="vaultchan/12" class="tgme_widget_message">
              <video src="https://cdn4.telesco.pe/file/x.mp4"></video>
            </div>
        """.trimIndent()
        val page = parseTelegramChannelPage(html, "vaultchan")
        assertEquals(listOf(10L, 11L, 12L), page.allIds)
        assertEquals(listOf(10L, 12L), page.mediaIds)
    }

    @Test
    fun `telegram getFile gate is unverified and invalid id is broken`() {
        val found = parseTelegramGetFileProbe(
            """{"ok":true,"result":{"file_id":"x","file_size":42}}""",
        )
        assertTrue(found is TelegramFileProbe.Found)
        val gate = parseTelegramGetFileProbe(
            """{"ok":false,"description":"Bad Request: file is too big"}""",
        )
        assertTrue(gate is TelegramFileProbe.Unverified)
        val broken = parseTelegramGetFileProbe(
            """{"ok":false,"description":"Bad Request: invalid file id"}""",
        )
        assertTrue(broken is TelegramFileProbe.Broken)
    }

    @Test
    fun `image probe verdicts never call refusal broken`() {
        assertEquals(
            ResolveProbeStatus.FOUND,
            classifyImageProbe(UploadDestination.IMGBB, 200, "image/jpeg").status,
        )
        assertEquals(
            ResolveProbeStatus.BROKEN,
            classifyImageProbe(UploadDestination.IMGBB, 404, "").status,
        )
        assertEquals(
            ResolveProbeStatus.UNVERIFIED,
            classifyImageProbe(UploadDestination.PIXVID, 403, "text/html").status,
        )
        assertEquals(
            ResolveProbeStatus.UNVERIFIED,
            classifyImageProbe(UploadDestination.PIXVID, 200, "text/html").status,
        )
    }

    @Test
    fun `telegram message id reads from stored post urls`() {
        assertEquals(123L, telegramMessageIdFromUrl("https://t.me/vaultchan/123"))
        assertEquals(456L, telegramMessageIdFromUrl("https://t.me/c/999888/456"))
        assertEquals(null, telegramMessageIdFromUrl("https://example.com/x"))
    }
}
