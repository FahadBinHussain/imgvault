package com.imgvault.app.data.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the shared provider catalog — a port of
 * `packages/shared/providerCatalog.js` (+ `hostUploadLimits.js`).
 * The host lists, the defaults and the caps live here and nowhere
 * else: a host or cap change is one edit in the catalog, and these
 * tests fail if a caller re-hardcodes one.
 */
class ProviderCatalogTest {

    private val mb = 1024L * 1024

    // --- the host lists ---

    @Test
    fun `image hosts are pixvid imgbb telegram in catalog order`() {
        assertEquals(
            listOf("pixvid", "imgbb", "telegram"),
            ProviderCatalog.IMAGE_UPLOAD_SERVICES.map { it.key },
        )
    }

    @Test
    fun `video hosts are filemoon udrop terabox telegram in catalog order`() {
        assertEquals(
            listOf("filemoon", "udrop", "terabox", "telegram"),
            ProviderCatalog.VIDEO_UPLOAD_SERVICES.map { it.key },
        )
    }

    @Test
    fun `audio hosts are the video hosts minus filemoon`() {
        assertEquals(
            listOf("udrop", "terabox", "telegram"),
            ProviderCatalog.AUDIO_UPLOAD_SERVICES.map { it.key },
        )
        assertTrue(ProviderCatalog.VIDEO_UPLOAD_SERVICES.first { it.key == "filemoon" }.videoOnly)
    }

    @Test
    fun `3d hosts are udrop terabox telegram`() {
        assertEquals(listOf("udrop", "terabox", "telegram"), ProviderCatalog.THREE_D_HOST_KEYS)
    }

    @Test
    fun `vault blob hosts are udrop terabox telegram, never filemoon`() {
        assertEquals(
            listOf("udrop", "terabox", "telegram"),
            ProviderCatalog.VAULT_BLOB_HOST_SERVICES.map { it.key },
        )
    }

    @Test
    fun `defaults match the shared schema`() {
        assertEquals("imgbb", ProviderCatalog.DEFAULT_IMAGE_SOURCE)
        assertEquals("filemoon", ProviderCatalog.DEFAULT_VIDEO_SOURCE)
        assertEquals("udrop", ProviderCatalog.DEFAULT_3D_SOURCE)
        assertEquals("udrop", ProviderCatalog.DEFAULT_AUDIO_SOURCE)
        assertEquals("udrop", ProviderCatalog.DEFAULT_VAULT_BLOB_HOST)
    }

    @Test
    fun `image options put the default first`() {
        assertEquals("imgbb", ProviderCatalog.IMAGE_SOURCE_OPTIONS.first().first)
    }

    @Test
    fun `video options put the default first`() {
        assertEquals("filemoon", ProviderCatalog.VIDEO_SOURCE_OPTIONS.first().first)
    }

    @Test
    fun `3d options put the default first`() {
        assertEquals("udrop", ProviderCatalog.THREE_D_SOURCE_OPTIONS.first().first)
    }

    @Test
    fun `unknown host looks up to null, never a throw`() {
        assertNull(ProviderCatalog.serviceForKey("megaupload"))
        assertNull(ProviderCatalog.serviceForKey(""))
        assertNull(destinationForHostKey("megaupload"))
    }

    @Test
    fun `host lookup is case-insensitive`() {
        assertEquals("imgbb", ProviderCatalog.serviceForKey("ImgBB")?.key)
        assertEquals(UploadDestination.IMGBB, destinationForHostKey("IMGBB"))
    }

    @Test
    fun `every destination round-trips through its host key`() {
        for (destination in UploadDestination.values()) {
            assertEquals(destination, destinationForHostKey(destination.hostKey))
        }
    }

    // --- configured checks ---

    @Test
    fun `telegram needs both the token and the channel`() {
        val service = ProviderCatalog.serviceForKey("telegram")!!
        assertFalse(service.isConfigured { null })
        assertFalse(service.isConfigured { if (it == "telegramBotToken") "token" else null })
        assertTrue(service.isConfigured { "x" })
    }

    @Test
    fun `udrop needs both keys`() {
        val service = ProviderCatalog.serviceForKey("udrop")!!
        assertFalse(service.isConfigured { if (it == "udropKey1") "k1" else null })
        assertTrue(service.isConfigured { "x" })
    }

    @Test
    fun `terabox is always configured`() {
        assertTrue(ProviderCatalog.serviceForKey("terabox")!!.isConfigured { null })
    }

    // --- caps ---

    @Test
    fun `telegram document cap is 20 MB, mp4 cap is 50 MB`() {
        val doc = describeCatalogHostUploadLimit("telegram", "notes.pdf", "application/pdf")
        assertEquals(20 * mb, doc?.maxBytes)
        val mp4 = describeCatalogHostUploadLimit("telegram", "clip.mp4", "")
        assertEquals(50 * mb, mp4?.maxBytes)
        val mp4Mime = describeCatalogHostUploadLimit("telegram", "clip", "video/mp4")
        assertEquals(50 * mb, mp4Mime?.maxBytes)
    }

    @Test
    fun `telegram with a native host lifts to 2 GB`() {
        val limit = describeCatalogHostUploadLimit(
            "telegram", "big.mkv", "video/x-matroska", hasNativeHost = true,
        )
        assertEquals(2000 * mb, limit?.maxBytes)
    }

    @Test
    fun `imgbb cap is 32 MB`() {
        val limit = describeCatalogHostUploadLimit("imgbb", "photo.jpg", "image/jpeg")
        assertEquals(32 * mb, limit?.maxBytes)
        assertEquals("imgbb", limit?.hostKey)
    }

    @Test
    fun `terabox pixvid filemoon udrop publish no cap`() {
        for (host in listOf("terabox", "pixvid", "filemoon", "udrop")) {
            assertNull(
                "expected $host to be uncapped",
                describeCatalogHostUploadLimit(host, "big.bin", "application/octet-stream"),
            )
        }
    }

    @Test
    fun `unknown host has no cap`() {
        assertNull(describeCatalogHostUploadLimit("megaupload", "f.bin", ""))
    }

    // --- vault blob hosts ---

    @Test
    fun `vault blob options label telegram with its cap note`() {
        val options = ProviderCatalog.vaultBlobHostOptions().toMap()
        assertTrue(options["telegram"].orEmpty().contains("MTProto"))
        assertEquals("uDrop", options["udrop"])
    }

    @Test
    fun `normalize vault hosts falls back to udrop on empty or unknown`() {
        assertEquals(listOf("udrop"), ProviderCatalog.normalizeVaultBlobHostKeys(null))
        assertEquals(listOf("udrop"), ProviderCatalog.normalizeVaultBlobHostKeys(emptyList()))
        assertEquals(listOf("udrop"), ProviderCatalog.normalizeVaultBlobHostKeys(listOf("megaupload")))
        assertEquals(listOf("telegram"), ProviderCatalog.normalizeVaultBlobHostKeys(listOf("telegram")))
        assertEquals(
            listOf("terabox", "telegram"),
            ProviderCatalog.normalizeVaultBlobHostKeys(listOf("terabox", "nope", "telegram")),
        )
    }
}
