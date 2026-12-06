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
 * Pins the Pixvid /api/1/upload port: the answer parser, the request
 * shape (URL, multipart `source` + `key` fields), and the loud
 * missing-key failure. Pure + interceptor-faked HTTP — no live key.
 */
class PixvidUploaderTest {

    private fun tempImage(): File {
        val file = File.createTempFile("pixvid-test", ".jpg")
        file.writeBytes("fake-image-bytes".toByteArray())
        return file
    }

    @Test
    fun `success answer yields the image links`() {
        val raw = """{"status_code":200,"image":{"url":"https://pixvid.org/images/abc.jpg","delete_url":"https://pixvid.org/delete/xyz","display_url":"https://pixvid.org/images/abc.jpg"}}"""
        val result = parsePixvidResponse(raw)
        assertEquals("https://pixvid.org/images/abc.jpg", result.url)
        assertEquals("https://pixvid.org/delete/xyz", result.deleteUrl)
        assertEquals("https://pixvid.org/images/abc.jpg", result.displayUrl)
    }

    @Test
    fun `failed answer throws with the server message`() {
        val raw = """{"status_code":400,"error":{"message":"Invalid API key"}}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parsePixvidResponse(raw) }
        assertEquals("Pixvid upload failed: Invalid API key", thrown.message)
    }

    @Test
    fun `non-json answer throws loudly`() {
        val thrown = assertThrows(ImgVaultException::class.java) { parsePixvidResponse("<html>not json</html>") }
        assertEquals("Pixvid upload failed: the server answered with something that is not JSON.", thrown.message)
    }

    @Test
    fun `success without image data throws loudly`() {
        val thrown = assertThrows(ImgVaultException::class.java) { parsePixvidResponse("""{"status_code":200}""") }
        assertEquals("Pixvid upload failed: the answer has no image data.", thrown.message)
    }

    @Test
    fun `success without a url throws loudly`() {
        val raw = """{"status_code":200,"image":{"delete_url":"https://pixvid.org/delete/xyz"}}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parsePixvidResponse(raw) }
        assertEquals("Pixvid upload failed: the answer has no image URL.", thrown.message)
    }

    @Test
    fun `upload posts source file plus key to the pixvid endpoint`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ ->
            200 to """{"status_code":200,"image":{"url":"https://pixvid.org/images/abc.jpg","delete_url":"https://pixvid.org/delete/xyz","display_url":"https://pixvid.org/images/abc.jpg"}}"""
        }
        val result = PixvidUploader(client, "pixvid-key-123").uploadImage(tempImage(), "photo.jpg")
        assertEquals("https://pixvid.org/images/abc.jpg", result.url)
        assertEquals(1, captured.size)
        val request = captured[0]
        assertEquals("POST", request.method)
        assertEquals("https://pixvid.org/api/1/upload", request.url.toString())
        val body = request.bodyText()
        assertTrue(body.contains("name=\"source\""))
        assertTrue(body.contains("filename=\"photo.jpg\""))
        assertTrue(body.contains("fake-image-bytes"))
        assertTrue(body.contains("name=\"key\""))
        assertTrue(body.contains("pixvid-key-123"))
    }

    @Test
    fun `http error throws loudly with the status`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ -> 500 to "boom" }
        try {
            PixvidUploader(client, "pixvid-key-123").uploadImage(tempImage(), "photo.jpg")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("Pixvid upload failed: HTTP 500.", e.message)
        }
    }

    @Test
    fun `blank key fails loudly naming the settings field`() = runTest {
        val captured = mutableListOf<Request>()
        val client = fakeHttpClient(captured) { _ -> 200 to "{}" }
        try {
            PixvidUploader(client, "  ").uploadImage(tempImage(), "photo.jpg")
            fail("expected ImgVaultException")
        } catch (e: ImgVaultException) {
            assertEquals("No Pixvid API key is configured — add it in Settings.", e.message)
        }
        assertTrue(captured.isEmpty())
    }
}
