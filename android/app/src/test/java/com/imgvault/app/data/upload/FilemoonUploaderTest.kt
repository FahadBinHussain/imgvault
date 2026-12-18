package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import java.io.File
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Filemoon port: the server-lookup + upload answer parsers,
 * the two-step request shapes (GET server, then POST file + key), the
 * duration rejection kept verbatim, and the loud missing-key failure.
 * Canned responses only — no live Filemoon upload is ever attempted
 * (the account is disabled, restore appeal pending).
 */
class FilemoonUploaderTest {

    private val serverJson =
        """{"status":200,"result":"https://s1.filemoon.sx/upload","msg":"OK"}"""
    private val uploadJson =
        """{"status":200,"files":[{"filecode":"fm123abc","filename":"clip.mp4"}]}"""

    private fun tempVideo(): File {
        val file = File.createTempFile("filemoon-test", ".mp4")
        file.writeBytes("fake-video-bytes".toByteArray())
        return file
    }

    @Test
    fun `server answer yields the upload server url`() {
        assertEquals("https://s1.filemoon.sx/upload", parseFilemoonServerResponse(serverJson))
    }

    @Test
    fun `server answer with a bad status throws with the message`() {
        val raw = """{"status":403,"msg":"Invalid API key"}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseFilemoonServerResponse(raw) }
        assertEquals("Failed to get Filemoon upload server: Invalid API key", thrown.message)
    }

    @Test
    fun `server non-json answer throws loudly`() {
        val thrown = assertThrows(ImgVaultException::class.java) { parseFilemoonServerResponse("<html>no</html>") }
        assertEquals(
            "Failed to get Filemoon upload server: the server answered with something that is not JSON.",
            thrown.message,
        )
    }

    @Test
    fun `upload answer builds watch and direct urls from the filecode`() {
        val result = parseFilemoonUploadResponse(uploadJson)
        assertEquals("fm123abc", result.filecode)
        assertEquals("clip.mp4", result.fileName)
        assertEquals("https://filemoon.sx/d/fm123abc", result.watchUrl)
        assertEquals("https://filemoon.sx/e/fm123abc", result.directUrl)
    }

    @Test
    fun `duration rejection keeps the raw status in the error`() {
        val raw = """{"status":"0:0:0:video is too long","files":[]}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseFilemoonUploadResponse(raw) }
        assertEquals("Filemoon upload failed: 0:0:0:video is too long", thrown.message)
    }

    @Test
    fun `upload answer with no files throws loudly`() {
        val raw = """{"status":200,"files":[]}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseFilemoonUploadResponse(raw) }
        assertEquals("Filemoon upload failed: Upload failed", thrown.message)
    }

    @Test
    fun `upload answer without a filecode throws loudly`() {
        val raw = """{"status":200,"files":[{"filename":"clip.mp4"}]}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseFilemoonUploadResponse(raw) }
        assertEquals("Filemoon upload failed: the answer has no filecode.", thrown.message)
    }

    @Test
    fun `upload looks up the server then posts the file to it`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { request ->
            when {
                request.url.toString().startsWith("https://api.byse.sx/upload/server") -> 200 to serverJson
                request.url.toString() == "https://s1.filemoon.sx/upload" -> 200 to uploadJson
                else -> 404 to "{}"
            }
        }
        val result = FilemoonUploader(client, "filemoon-key-123").uploadVideo(tempVideo(), "clip.mp4")
        assertEquals("https://filemoon.sx/d/fm123abc", result.watchUrl)
        assertEquals("https://filemoon.sx/e/fm123abc", result.directUrl)
        assertEquals(2, captured.size)
        val serverRequest = captured[0]
        assertEquals("GET", serverRequest.method)
        assertEquals("https://api.byse.sx/upload/server?key=filemoon-key-123", serverRequest.url.toString())
        val uploadRequest = captured[1]
        assertEquals("POST", uploadRequest.method)
        assertEquals("https://s1.filemoon.sx/upload", uploadRequest.url.toString())
        val body = uploadRequest.bodyText()
        assertTrue(body.contains("name=\"file\""))
        assertTrue(body.contains("filename=\"clip.mp4\""))
        assertTrue(body.contains("fake-video-bytes"))
        assertTrue(body.contains("name=\"key\""))
        assertTrue(body.contains("filemoon-key-123"))
    }

    @Test
    fun `blank key fails loudly naming the settings field`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ -> 200 to "{}" }
        try {
            FilemoonUploader(client, "").uploadVideo(tempVideo(), "clip.mp4")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("No Filemoon API key is configured — add it in Settings.", e.message)
        }
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `delete posts the filecode to the byse api`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ ->
            200 to """{"status":200,"msg":"OK"}"""
        }
        FilemoonUploader(client, "filemoon-key-123").deleteFile("abc123")
        assertEquals(1, captured.size)
        val url = captured[0].url
        assertEquals("api.byse.sx", url.host)
        assertEquals("/file/delete", url.encodedPath)
        assertEquals("abc123", url.queryParameter("file_code"))
        assertEquals("filemoon-key-123", url.queryParameter("key"))
    }

    @Test
    fun `delete rejection throws with the server message`() {
        try {
            parseFilemoonDeleteResponse("""{"status":403,"msg":"file not found"}""")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("Filemoon delete failed: file not found", e.message)
        }
    }

    @Test
    fun `delete non-json answer throws loudly`() {
        try {
            parseFilemoonDeleteResponse("<html>nope</html>")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertTrue(e.message!!.contains("not JSON"))
        }
    }
}
