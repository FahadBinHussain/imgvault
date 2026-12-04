package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.trash.TelegramDeleteOutcome
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pins the Bot API `deleteMessage` answer parse (1.0.50) — the hop
 * between the wire and `TrashLogic.classifyTelegramDelete`. The
 * "message to delete not found" body is the 48h retry-release path.
 *
 * Plus the sendVideo path: mp4 goes out as `sendVideo` and the public
 * CDN hotlink is scraped off the channel page (extension parity);
 * a non-mp4 document over 20 MB fails LOUDLY before any byte is sent
 * (the getFile gate). No live token, no live channel — every HTTP
 * call is answered by [fakeHttpClient].
 */
class TelegramUploaderTest {

    private fun sparseFile(name: String, sizeBytes: Long): File {
        val file = File.createTempFile("tg-test-", "-$name")
        file.deleteOnExit()
        RandomAccessFile(file, "rw").use { it.setLength(sizeBytes) }
        return file
    }

    private fun smallFile(name: String): File {
        val file = File.createTempFile("tg-test-", "-$name")
        file.deleteOnExit()
        file.writeBytes(ByteArray(1024) { 0x41 })
        return file
    }

    private fun sendVideoOk(messageId: Long = 123L) =
        """{"ok":true,"result":{"message_id":$messageId,"video":{"file_id":"VID123","mime_type":"video/mp4","file_name":"clip.mp4"}}}"""

    private fun sendDocumentOk(messageId: Long = 124L) =
        """{"ok":true,"result":{"message_id":$messageId,"document":{"file_id":"DOC123","mime_type":"image/png","file_name":"photo.png"}}}"""

    private fun channelPageHtml(channel: String = "mychannel", messageId: Long = 123L) =
        """<html><body><div data-post="$channel/$messageId">""" +
            """<video src="https://cdn1.telesco.pe/file/abc123.mp4"></video>""" +
            """<img src="https://cdn2.telesco.pe/file/poster456.jpg">""" +
            """</div><div data-post="$channel/122">old</div></body></html>"""

    @Test
    fun `ok answer deletes`() {
        assertEquals(
            TelegramDeleteOutcome.Deleted,
            parseDeleteMessageResponse("""{"ok":true,"result":true}"""),
        )
    }

    @Test
    fun `manually deleted post releases the row on retry`() {
        // a >48h post the user deleted by hand in the channel: the first
        // delete threw CantDelete48h and the row stayed in trash; the
        // retry answers exactly this, maps to AlreadyGone, and
        // HostDeleter lets the row delete go ahead.
        assertEquals(
            TelegramDeleteOutcome.AlreadyGone,
            parseDeleteMessageResponse(
                """{"ok":false,"error_code":400,"description":"Bad Request: message to delete not found"}""",
            ),
        )
    }

    @Test
    fun `cant delete is the 48h window`() {
        assertEquals(
            TelegramDeleteOutcome.CantDelete48h,
            parseDeleteMessageResponse(
                """{"ok":false,"error_code":400,"description":"Bad Request: message can't be deleted"}""",
            ),
        )
    }

    @Test
    fun `other bot errors fail`() {
        val outcome = parseDeleteMessageResponse(
            """{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}""",
        )
        assertTrue(outcome is TelegramDeleteOutcome.Failed)
    }

    @Test
    fun `non-json answer fails loudly`() {
        val outcome = parseDeleteMessageResponse("<html>not json</html>")
        assertTrue(outcome is TelegramDeleteOutcome.Failed)
    }

    // --- sendVideo vs sendDocument dispatch ---

    @Test
    fun `upload picks sendVideo for mp4`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { request ->
            when {
                request.url.toString().contains("/sendVideo") -> 200 to sendVideoOk()
                request.url.host == "t.me" -> 200 to channelPageHtml()
                else -> 404 to """{"ok":false,"description":"not found"}"""
            }
        }
        val result = TelegramUploader(http).upload(
            token = "TOK", channelId = "mychannel",
            file = smallFile("clip.mp4"), fileName = "clip.mp4", mimeType = "video/mp4",
        )
        assertEquals("sendVideo", result.method)
        assertEquals("VID123", result.fileId)
        assertEquals(123L, result.messageId)
        assertTrue(captured.any { it.url.toString().contains("/sendVideo") })
        assertFalse(captured.any { it.url.toString().contains("/sendDocument") })
    }

    @Test
    fun `upload picks sendDocument for mov`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { request ->
            if (request.url.toString().contains("/sendDocument")) 200 to sendDocumentOk()
            else 404 to """{"ok":false,"description":"not found"}"""
        }
        val result = TelegramUploader(http).upload(
            token = "TOK", channelId = "mychannel",
            file = smallFile("clip.mov"), fileName = "clip.mov", mimeType = "video/quicktime",
        )
        assertEquals("sendDocument", result.method)
        assertEquals("DOC123", result.fileId)
        assertTrue(captured.any { it.url.toString().contains("/sendDocument") })
        assertFalse(captured.any { it.url.toString().contains("/sendVideo") })
    }

    @Test
    fun `sendVideo posts the video field with supports_streaming`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { request ->
            when {
                request.url.toString().contains("/sendVideo") -> 200 to sendVideoOk()
                request.url.host == "t.me" -> 200 to channelPageHtml()
                else -> 404 to """{"ok":false,"description":"not found"}"""
            }
        }
        TelegramUploader(http).uploadVideo(
            token = "TOK", channelId = "mychannel",
            file = smallFile("clip.mp4"), fileName = "clip.mp4",
            scrapeDelayMs = 0L,
        )
        val send = captured.first { it.url.toString().contains("/sendVideo") }
        val body = send.bodyText()
        assertTrue(body.contains("name=\"video\""))
        assertTrue(body.contains("supports_streaming"))
        assertTrue(body.contains("clip.mp4"))
    }

    // --- the CDN scrape ---

    @Test
    fun `sendVideo stores the scraped CDN hotlink and post page`() = runBlocking {
        val http = fakeHttpClient(mutableListOf()) { request ->
            when {
                request.url.toString().contains("/sendVideo") -> 200 to sendVideoOk()
                request.url.host == "t.me" -> 200 to channelPageHtml()
                else -> 404 to """{"ok":false,"description":"not found"}"""
            }
        }
        val result = TelegramUploader(http).uploadVideo(
            token = "TOK", channelId = "mychannel",
            file = smallFile("clip.mp4"), fileName = "clip.mp4",
            scrapeDelayMs = 0L,
        )
        assertEquals("https://cdn1.telesco.pe/file/abc123.mp4", result.directUrl)
        assertEquals("https://t.me/mychannel/123", result.watchUrl)
        assertEquals("https://cdn2.telesco.pe/file/poster456.jpg", result.thumbUrl)
    }

    @Test
    fun `sendVideo on a private channel stores the post page, never scrapes`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { request ->
            if (request.url.toString().contains("/sendVideo")) 200 to sendVideoOk()
            else 404 to """{"ok":false,"description":"not found"}"""
        }
        val result = TelegramUploader(http).uploadVideo(
            token = "TOK", channelId = "-1003959088547",
            file = smallFile("clip.mp4"), fileName = "clip.mp4",
            scrapeDelayMs = 0L,
        )
        assertEquals("https://t.me/c/3959088547/123", result.directUrl)
        assertEquals("https://t.me/c/3959088547/123", result.watchUrl)
        assertTrue(result.thumbUrl.isEmpty())
        assertFalse(captured.any { it.url.host == "t.me" })
    }

    @Test
    fun `sendVideo with no CDN url deletes the posted message and fails`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { request ->
            when {
                request.url.toString().contains("/sendVideo") -> 200 to sendVideoOk()
                request.url.toString().contains("/deleteMessage") -> 200 to """{"ok":true,"result":true}"""
                request.url.host == "t.me" -> 200 to "<html><body>no post here</body></html>"
                else -> 404 to """{"ok":false,"description":"not found"}"""
            }
        }
        try {
            TelegramUploader(http).uploadVideo(
                token = "TOK", channelId = "mychannel",
                file = smallFile("clip.mp4"), fileName = "clip.mp4",
                scrapeDelayMs = 0L,
            )
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertTrue(e.message.orEmpty().contains("no media CDN url"))
            assertTrue(e.message.orEmpty().contains("removed again"))
        }
        assertTrue(captured.any { it.url.toString().contains("/deleteMessage") })
    }

    // --- the 20 MB getFile gate ---

    @Test
    fun `document over 20 MB fails before any HTTP call`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { _ -> 200 to sendDocumentOk() }
        try {
            TelegramUploader(http).uploadDocument(
                token = "TOK", channelId = "mychannel",
                file = sparseFile("notes.pdf", 20L * 1024 * 1024 + 1),
                fileName = "notes.pdf", mimeType = "application/pdf",
            )
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertTrue(e.message.orEmpty().contains("getFile"))
            assertTrue(e.message.orEmpty().contains("20.0 MB"))
        }
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `document at exactly 20 MB goes out`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { request ->
            if (request.url.toString().contains("/sendDocument")) 200 to sendDocumentOk()
            else 404 to """{"ok":false,"description":"not found"}"""
        }
        val result = TelegramUploader(http).uploadDocument(
            token = "TOK", channelId = "mychannel",
            file = sparseFile("notes.pdf", 20L * 1024 * 1024),
            fileName = "notes.pdf", mimeType = "application/pdf",
        )
        assertEquals("DOC123", result.fileId)
        assertEquals(1, captured.size)
    }

    @Test
    fun `mp4 over 50 MB fails naming the sendVideo cap`() = runBlocking {
        val captured = mutableListOf<Request>()
        val http = fakeHttpClient(captured) { _ -> 200 to sendVideoOk() }
        try {
            TelegramUploader(http).uploadVideo(
                token = "TOK", channelId = "mychannel",
                file = sparseFile("clip.mp4", 50L * 1024 * 1024 + 1),
                fileName = "clip.mp4",
                scrapeDelayMs = 0L,
            )
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertTrue(e.message.orEmpty().contains("50.0 MB"))
        }
        assertTrue(captured.isEmpty())
    }

    // --- the pure post-page parse ---

    @Test
    fun `parseTelegramPostMedia extracts mp4 and poster`() {
        val media = parseTelegramPostMedia(channelPageHtml(), "mychannel", 123)
        assertEquals("https://cdn1.telesco.pe/file/abc123.mp4", media?.mp4Url)
        assertEquals("https://cdn2.telesco.pe/file/poster456.jpg", media?.posterUrl)
    }

    @Test
    fun `parseTelegramPostMedia is null when the post is not on the page yet`() {
        assertNull(parseTelegramPostMedia("<html><body>loading</body></html>", "mychannel", 123))
    }

    @Test
    fun `parseTelegramPostMedia is null when the post carries no cdn url`() {
        val html = """<div data-post="mychannel/123">text only</div><div data-post="mychannel/122">old</div>"""
        assertNull(parseTelegramPostMedia(html, "mychannel", 123))
    }
}
