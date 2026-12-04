package com.imgvault.app.data.vault

import com.imgvault.app.core.crypto.VaultCrypto
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultRepository
import com.imgvault.app.data.model.MediaItem
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the vault preview derivation (port of `vaultPreview.js`
 * `runExtraction`): the mid-frame is located, decoded and STORED in the
 * stored shape — `public.media_item_previews`, `preview_encrypted`, the
 * same single-shot AES-GCM container as the metadata — so a stored
 * preview decrypts back to the exact JPEG bytes with
 * `decryptPreviewBytes`. No vault key, no host, no Neon: the range
 * source is in-memory and the decoder is a stub.
 */
class VaultPreviewDerivationTest {

    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    private fun jpegBytes(seed: Int): ByteArray =
        ByteArray(200) { (seed + it).toByte() }

    private fun videoItem(id: String = "vid-1"): VaultItem = VaultItem(
        id = id,
        fileName = "clip.mp4",
        mimeType = "video/mp4",
        sizeBytes = 0L,
        hosts = listOf("terabox"),
        raw = MediaItem(id = id),
        isVideo = true,
    )

    /** an in-memory plaintext range source over fixed bytes */
    private class MemorySource(
        private val plain: ByteArray,
        override val chunkSize: Int = 8 * 1024 * 1024,
    ) : PlaintextRangeSource {
        override val totalBytes: Long get() = plain.size.toLong()
        override fun readPlain(start: Long, endInclusive: Long): ByteArray =
            plain.copyOfRange(start.toInt(), endInclusive.toInt() + 1)
    }

    private fun deriver(
        plain: ByteArray,
        chunkSize: Int = 8 * 1024 * 1024,
        decoder: FrameDecoder,
        saved: MutableList<Pair<String, String>>,
        locked: Boolean = false,
    ): VaultPreviewDeriver = VaultPreviewDeriver(
        masterKey = { if (locked) null else key },
        resolveVideoSource = { item ->
            VaultRepository.VaultVideoSource("https://example.com/blob.bin", key)
        },
        savePreview = { id, b64 -> saved += id to b64 },
        frameDecoder = decoder,
        readerFactory = { _, _ -> MemorySource(plain, chunkSize) },
    )

    @Test
    fun `derivation stores the preview in the stored shape`() {
        val saved = mutableListOf<Pair<String, String>>()
        val jpeg = jpegBytes(7)
        val d = deriver(
            plain = TestMp4.build(),
            decoder = FrameDecoder { DecodedFrame(meanLuma = 100.0, sdLuma = 50.0, jpeg = jpeg) },
            saved = saved,
        )
        val out = runBlocking { d.deriveOrThrow(videoItem()) }
        assertArrayEquals(jpeg, out)
        assertEquals(1, saved.size)
        assertEquals("vid-1", saved[0].first)
        // the stored row decrypts with the vault key to the exact JPEG
        assertArrayEquals(jpeg, VaultCrypto.decryptPreviewBytes(key, saved[0].second))
    }

    @Test
    fun `derivation fails loudly when there is no moov and stores nothing`() {
        val saved = mutableListOf<Pair<String, String>>()
        val d = deriver(
            plain = TestMp4.build(withMoov = false),
            decoder = FrameDecoder { DecodedFrame(100.0, 50.0, jpegBytes(1)) },
            saved = saved,
        )
        val error = assertThrows(VaultPreviewDerivationException::class.java) {
            runBlocking { d.deriveOrThrow(videoItem()) }
        }
        assertTrue(error.message!!.contains("moov not found"))
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `derivation fails loudly for a legacy single-shot blob`() {
        val saved = mutableListOf<Pair<String, String>>()
        val d = deriver(
            plain = TestMp4.build(),
            chunkSize = 0, // legacy: no chunk layout
            decoder = FrameDecoder { DecodedFrame(100.0, 50.0, jpegBytes(1)) },
            saved = saved,
        )
        val error = assertThrows(VaultPreviewDerivationException::class.java) {
            runBlocking { d.deriveOrThrow(videoItem()) }
        }
        assertTrue(error.message!!.contains("legacy"))
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `derivation fails loudly when the vault is locked`() {
        val saved = mutableListOf<Pair<String, String>>()
        val d = deriver(
            plain = TestMp4.build(),
            decoder = FrameDecoder { DecodedFrame(100.0, 50.0, jpegBytes(1)) },
            saved = saved,
            locked = true,
        )
        val error = assertThrows(VaultPreviewDerivationException::class.java) {
            runBlocking { d.deriveOrThrow(videoItem()) }
        }
        assertTrue(error.message!!.contains("locked"))
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `all black candidates still store the most detailed one`() {
        val saved = mutableListOf<Pair<String, String>>()
        val frames = listOf(
            DecodedFrame(meanLuma = 5.0, sdLuma = 2.0, jpeg = jpegBytes(1)),
            DecodedFrame(meanLuma = 6.0, sdLuma = 9.0, jpeg = jpegBytes(2)),
            DecodedFrame(meanLuma = 4.0, sdLuma = 3.0, jpeg = jpegBytes(3)),
        )
        var calls = 0
        val d = deriver(
            plain = TestMp4.build(),
            decoder = FrameDecoder { frames[calls++] },
            saved = saved,
        )
        val out = runBlocking { d.deriveOrThrow(videoItem()) }
        // every candidate looked black/fade — the most detailed (sd 9) wins,
        // like the extension's "using the most detailed one"
        assertArrayEquals(jpegBytes(2), out)
        assertEquals(1, saved.size)
        assertArrayEquals(jpegBytes(2), VaultCrypto.decryptPreviewBytes(key, saved[0].second))
    }

    @Test
    fun `a usable frame stops the candidate walk`() {
        val saved = mutableListOf<Pair<String, String>>()
        var calls = 0
        val d = deriver(
            plain = TestMp4.build(),
            decoder = FrameDecoder {
                calls++
                DecodedFrame(meanLuma = 100.0, sdLuma = 50.0, jpeg = jpegBytes(calls))
            },
            saved = saved,
        )
        runBlocking { d.deriveOrThrow(videoItem()) }
        // the middle frame (ratio 0.5) was usable — 0.25 / 0.75 never ran
        assertEquals(1, calls)
    }

    @Test
    fun `derive returns null instead of throwing and keeps Missing`() {
        val saved = mutableListOf<Pair<String, String>>()
        val d = deriver(
            plain = TestMp4.build(withMoov = false),
            decoder = FrameDecoder { DecodedFrame(100.0, 50.0, jpegBytes(1)) },
            saved = saved,
        )
        assertNull(runBlocking { d.derive(videoItem()) })
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `fragmented mp4 decodes the head window directly`() {
        val saved = mutableListOf<Pair<String, String>>()
        val jpeg = jpegBytes(9)
        var decodedBytes: ByteArray? = null
        val d = deriver(
            plain = TestMp4.build(withMvex = true),
            decoder = FrameDecoder { bytes ->
                decodedBytes = bytes
                DecodedFrame(100.0, 50.0, jpeg)
            },
            saved = saved,
        )
        val out = runBlocking { d.deriveOrThrow(videoItem()) }
        assertArrayEquals(jpeg, out)
        // the decoder got the whole head window, not a rebuilt frame
        assertNotNull(decodedBytes)
        assertTrue(decodedBytes!!.size > 1000)
        assertEquals(1, saved.size)
    }

    @Test
    fun `unsupported container fails loudly`() {
        val saved = mutableListOf<Pair<String, String>>()
        val garbage = ByteArray(4096) { 0x7F }
        val d = deriver(
            plain = garbage,
            decoder = FrameDecoder { DecodedFrame(100.0, 50.0, jpegBytes(1)) },
            saved = saved,
        )
        val error = assertThrows(VaultPreviewDerivationException::class.java) {
            runBlocking { d.deriveOrThrow(videoItem()) }
        }
        assertTrue(error.message!!.contains("unsupported container"))
        assertTrue(saved.isEmpty())
    }
}
