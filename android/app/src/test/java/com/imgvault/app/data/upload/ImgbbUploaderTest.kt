package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Pins the ImgBB /1/upload answer parser (1.0.46). Pure JSON — no
 * Android, no network — so the upload result shape is pinned without
 * a live ImgBB key.
 */
class ImgbbUploaderTest {

    @Test
    fun `success answer yields the image links`() {
        val raw = """{"success":true,"data":{"url":"https://i.ibb.co/abc/photo.jpg","delete_url":"https://ibb.co/delete/xyz","display_url":"https://i.ibb.co/abc/photo.jpg","thumb":{"url":"https://i.ibb.co/abc/photo-th.jpg"}}}"""
        val result = parseImgbbResponse(raw)
        assertEquals("https://i.ibb.co/abc/photo.jpg", result.url)
        assertEquals("https://ibb.co/delete/xyz", result.deleteUrl)
        assertEquals("https://i.ibb.co/abc/photo.jpg", result.displayUrl)
        assertEquals("https://i.ibb.co/abc/photo-th.jpg", result.thumbUrl)
    }

    @Test
    fun `failed answer throws with the server message`() {
        val raw = """{"success":false,"error":{"message":"Invalid API key","code":100}}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseImgbbResponse(raw) }
        assertEquals("ImgBB upload failed: Invalid API key", thrown.message)
    }

    @Test
    fun `non-json answer throws loudly`() {
        val thrown = assertThrows(ImgVaultException::class.java) { parseImgbbResponse("<html>not json</html>") }
        assertEquals("ImgBB upload failed: the server answered with something that is not JSON.", thrown.message)
    }

    @Test
    fun `success without image data throws loudly`() {
        val thrown = assertThrows(ImgVaultException::class.java) { parseImgbbResponse("""{"success":true}""") }
        assertEquals("ImgBB upload failed: the answer has no image data.", thrown.message)
    }

    @Test
    fun `success without a url throws loudly`() {
        val raw = """{"success":true,"data":{"delete_url":"https://ibb.co/delete/xyz"}}"""
        val thrown = assertThrows(ImgVaultException::class.java) { parseImgbbResponse(raw) }
        assertEquals("ImgBB upload failed: the answer has no image URL.", thrown.message)
    }
}
