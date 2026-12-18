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
 * Pins the uDrop API v2 port: the direct-URL builder, the authorize /
 * upload answer parsers, the three-step request shapes (authorize →
 * upload → download), the download fallback, and the loud missing-key
 * failures. Canned responses only — no live uDrop account is touched.
 */
class UdropUploaderTest {

    private val authorizeJson =
        """{"_status":"success","data":{"access_token":"tok-abc","account_id":"acc-1"}}"""
    private val uploadJson =
        """{"_status":"success","data":[{"file_id":"f42","name":"clip.mp4","short_url":"https://www.udrop.com/s/xyz","url":"https://www.udrop.com/watch/xyz","delete_url":"https://www.udrop.com/del/xyz","delete_hash":"h1"}],"response":"ok"}"""
    private val downloadJson =
        """{"_status":"success","data":{"download_url":"https://dl.udrop.com/f42/clip.mp4"}}"""

    private fun tempVideo(): File {
        val file = File.createTempFile("udrop-test", ".mp4")
        file.writeBytes("fake-video-bytes".toByteArray())
        return file
    }

    @Test
    fun `direct url takes the code from the short url`() {
        assertEquals(
            "https://www.udrop.com/file/xyz/clip.mp4",
            buildUdropDirectUrl("f42", "clip.mp4", "https://www.udrop.com/s/xyz", "https://www.udrop.com/watch/abc"),
        )
    }

    @Test
    fun `direct url falls back to the watch url code`() {
        assertEquals(
            "https://www.udrop.com/file/abc/clip.mp4",
            buildUdropDirectUrl("f42", "clip.mp4", "", "https://www.udrop.com/watch/abc"),
        )
    }

    @Test
    fun `direct url falls back to the file id`() {
        assertEquals(
            "https://www.udrop.com/file/f42/clip.mp4",
            buildUdropDirectUrl("f42", "clip.mp4", "", ""),
        )
    }

    @Test
    fun `direct url is empty with no code at all`() {
        assertEquals("", buildUdropDirectUrl("", "clip.mp4", "", ""))
    }

    @Test
    fun `direct url encodes spaces in the filename`() {
        assertEquals(
            "https://www.udrop.com/file/f42/my%20clip.mp4",
            buildUdropDirectUrl("f42", "my clip.mp4", "", ""),
        )
    }

    @Test
    fun `authorize answer yields token and account`() {
        val auth = parseUdropAuthorizeResponse(authorizeJson)
        assertEquals("tok-abc", auth.accessToken)
        assertEquals("acc-1", auth.accountId)
    }

    @Test
    fun `authorize failure throws with the server message`() {
        val raw = """{"_status":"error","response":"Invalid keys"}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseUdropAuthorizeResponse(raw) }
        assertEquals("Failed to authorize with uDrop: Invalid keys", thrown.message)
    }

    @Test
    fun `upload answer yields watch and built direct urls`() {
        val result = parseUdropUploadResponse(uploadJson)
        assertEquals("f42", result.fileId)
        assertEquals("clip.mp4", result.fileName)
        assertEquals("https://www.udrop.com/watch/xyz", result.watchUrl)
        assertEquals("https://www.udrop.com/s/xyz", result.shortUrl)
        assertEquals("https://www.udrop.com/file/xyz/clip.mp4", result.directUrl)
        assertEquals("https://www.udrop.com/del/xyz", result.deleteUrl)
    }

    @Test
    fun `upload failure throws with the server message`() {
        val raw = """{"_status":"error","response":"Upload rejected"}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseUdropUploadResponse(raw) }
        assertEquals("UDrop upload failed: Upload rejected", thrown.message)
    }

    @Test
    fun `upload authorizes then posts the file then asks for the download url`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { request ->
            when (request.url.toString()) {
                "https://www.udrop.com/api/v2/authorize" -> 200 to authorizeJson
                "https://www.udrop.com/api/v2/file/upload" -> 200 to uploadJson
                "https://www.udrop.com/api/v2/file/download" -> 200 to downloadJson
                else -> 404 to "{}"
            }
        }
        val result = UDropUploader(client, "key-one", "key-two").uploadVideo(tempVideo(), "clip.mp4")
        assertEquals("https://dl.udrop.com/f42/clip.mp4", result.directUrl)
        assertEquals("https://www.udrop.com/watch/xyz", result.watchUrl)
        assertEquals(3, captured.size)

        val authorizeRequest = captured[0]
        assertEquals("POST", authorizeRequest.method)
        assertEquals("https://www.udrop.com/api/v2/authorize", authorizeRequest.url.toString())
        assertTrue(authorizeRequest.bodyText().contains("key1=key-one"))
        assertTrue(authorizeRequest.bodyText().contains("key2=key-two"))

        val uploadRequest = captured[1]
        assertEquals("POST", uploadRequest.method)
        assertEquals("https://www.udrop.com/api/v2/file/upload", uploadRequest.url.toString())
        val uploadBody = uploadRequest.bodyText()
        assertTrue(uploadBody.contains("name=\"upload_file\""))
        assertTrue(uploadBody.contains("filename=\"clip.mp4\""))
        assertTrue(uploadBody.contains("fake-video-bytes"))
        assertTrue(uploadBody.contains("name=\"access_token\""))
        assertTrue(uploadBody.contains("tok-abc"))
        assertTrue(uploadBody.contains("name=\"account_id\""))
        assertTrue(uploadBody.contains("acc-1"))

        val downloadRequest = captured[2]
        assertEquals("POST", downloadRequest.method)
        assertEquals("https://www.udrop.com/api/v2/file/download", downloadRequest.url.toString())
        assertTrue(downloadRequest.bodyText().contains("file_id=f42"))
    }

    @Test
    fun `a failed download step keeps the built direct url`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { request ->
            when (request.url.toString()) {
                "https://www.udrop.com/api/v2/authorize" -> 200 to authorizeJson
                "https://www.udrop.com/api/v2/file/upload" -> 200 to uploadJson
                else -> 500 to "boom"
            }
        }
        val result = UDropUploader(client, "key-one", "key-two").uploadVideo(tempVideo(), "clip.mp4")
        assertEquals("https://www.udrop.com/file/xyz/clip.mp4", result.directUrl)
        assertEquals(3, captured.size)
    }

    @Test
    fun `blank key1 fails loudly naming the settings field`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ -> 200 to "{}" }
        try {
            UDropUploader(client, "", "key-two").uploadVideo(tempVideo(), "clip.mp4")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("No uDrop key 1 is configured — add it in Settings.", e.message)
        }
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `blank key2 fails loudly naming the settings field`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ -> 200 to "{}" }
        try {
            UDropUploader(client, "key-one", " ").uploadVideo(tempVideo(), "clip.mp4")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("No uDrop key 2 is configured — add it in Settings.", e.message)
        }
        assertTrue(captured.isEmpty())
    }

    @Test
    fun `delete authorizes then posts the file id`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { request ->
            when {
                request.url.encodedPath.endsWith("/authorize") ->
                    200 to """{"_status":"success","data":{"access_token":"tok","account_id":"42"}}"""
                else -> 200 to """{"_status":"success"}"""
            }
        }
        UDropUploader(client, "key-one", "key-two").deleteFile("777")
        assertEquals(2, captured.size)
        assertTrue(captured[1].url.encodedPath.endsWith("/file/delete"))
        val body = captured[1].bodyText()
        assertTrue(body.contains("file_id=777"))
        assertTrue(body.contains("account_id=42"))
    }

    @Test
    fun `delete rejection throws with the server message`() {
        try {
            parseUdropDeleteResponse("""{"_status":"error","response":"file not found"}""")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("uDrop delete failed: file not found", e.message)
        }
    }
}
