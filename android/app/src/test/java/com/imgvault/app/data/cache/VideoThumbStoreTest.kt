package com.imgvault.app.data.cache

import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The disk half of the thumbnail store — file round-trip only. The network
 * half (stored URL, fresh TeraBox thumbnail, frame grab) cannot run in a
 * JVM test and is covered by the live phone check.
 */
class VideoThumbStoreTest {

    private fun store(): Pair<VideoThumbStore, File> {
        val dir = Files.createTempDirectory("thumbs-test").toFile()
        return VideoThumbStore(dir, OkHttpClient(), null) to dir
    }

    /** minimal JPEG: SOI + APP0 marker, the rest filler */
    private fun jpegBytes(): ByteArray {
        val bytes = ByteArray(128)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[2] = 0xFF.toByte()
        bytes[3] = 0xE0.toByte()
        return bytes
    }

    @Test
    fun `store then get round-trips the bytes`() {
        val (store, dir) = store()
        try {
            val file = store.storeBytes("abc-123", jpegBytes())
            assertNotNull(file)
            assertTrue(store.has("abc-123"))
            assertEquals(file, store.get("abc-123"))
            assertArrayEquals(jpegBytes(), file!!.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `unknown id has no thumbnail`() {
        val (store, dir) = store()
        try {
            assertNull(store.get("nope"))
            assertFalse(store.has("nope"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `non-image bytes are refused`() {
        val (store, dir) = store()
        try {
            val text = "this is an html error page, not an image".toByteArray()
            assertNull(store.storeBytes("x", text))
            assertFalse(store.has("x"))
            assertNull(store.storeBytes("y", ByteArray(0)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `unsafe id characters never escape the thumb dir`() {
        val (store, dir) = store()
        try {
            val file = store.storeBytes("../../evil", jpegBytes())
            assertNotNull(file)
            assertEquals(dir.canonicalPath, file!!.parentFile?.canonicalPath)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `isImageBytes accepts image magics and rejects text`() {
        assertTrue(VideoThumbStore.isImageBytes(jpegBytes()))
        val png = ByteArray(64)
        png[0] = 0x89.toByte(); png[1] = 0x50.toByte(); png[2] = 0x4E.toByte(); png[3] = 0x47.toByte()
        assertTrue(VideoThumbStore.isImageBytes(png))
        assertFalse(VideoThumbStore.isImageBytes("hello".toByteArray()))
        assertFalse(VideoThumbStore.isImageBytes(ByteArray(0)))
    }
}
