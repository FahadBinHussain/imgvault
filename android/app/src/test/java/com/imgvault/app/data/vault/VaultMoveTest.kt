package com.imgvault.app.data.vault

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.buildVaultBlobCopy
import com.imgvault.app.data.upload.buildVaultMetadataJson
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the vault move row shapes (port of the extension's
 * `moveItemToVault` / `restoreFromVault`): move-in blanks the plaintext
 * columns and marks the row vaulted, move-out restores the plaintext
 * columns and clears every vault key, and a locked vault fails loudly
 * naming the lock. No vault key, no host, no Neon — the SQL + params
 * are pinned here so a drift from the extension's row shape fails
 * loudly.
 */
class VaultMoveTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    private fun parse(raw: String): JsonObject = json.parseToJsonElement(raw).jsonObject

    private fun galleryVideo(): MediaItem = MediaItem(
        id = "gal-1",
        fileName = "clip.mp4",
        fileType = "video/mp4",
        isVideo = true,
        pageTitle = "A clip",
        sourcePageUrl = "https://example.com/p/1",
        width = 640,
        height = 360,
        extra = JsonObject(
            mapOf(
                "videoHosts" to JsonObject(
                    mapOf(
                        "terabox" to JsonObject(
                            mapOf(
                                "url" to JsonPrimitive("https://www.terabox.com/main?category=all&path=/clip.mp4"),
                                "directUrl" to JsonPrimitive("https://dm-d.terabox.com/file/x?fid=1-99"),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun galleryLink(): MediaItem = MediaItem(
        id = "link-1",
        isLink = true,
        kind = "link",
        pageTitle = "A page",
        description = "desc",
        linkUrl = "https://example.com/article",
        linkPreviewImageUrl = "https://example.com/og.jpg",
        faviconUrl = "https://example.com/favicon.ico",
        sourcePageUrl = "https://example.com/article",
    )

    // -- locked vault ------------------------------------------------------

    @Test
    fun `a locked vault fails loudly naming the lock`() {
        val error = assertThrows(Exception::class.java) { requireVaultUnlocked(null) }
        assertTrue(error.message!!.contains("locked"))
    }

    @Test
    fun `an unlocked vault passes the key through`() {
        assertEquals(key, requireVaultUnlocked(key))
    }

    // -- move-in source ------------------------------------------------------

    @Test
    fun `move-in takes the video direct url`() {
        assertEquals(
            "https://dm-d.terabox.com/file/x?fid=1-99",
            moveInSourceUrl(galleryVideo(), "terabox"),
        )
    }

    @Test
    fun `move-in has no source for a link`() {
        assertNull(moveInSourceUrl(galleryLink(), "terabox"))
    }

    @Test
    fun `move-in has no source when the item has no host links`() {
        assertNull(moveInSourceUrl(MediaItem(id = "x", isVideo = true), "terabox"))
    }

    // -- move-in media -------------------------------------------------------

    @Test
    fun `move-in media blanks the plaintext columns and marks vaulted`() {
        val copies = listOf(
            buildVaultBlobCopy(
                host = "terabox",
                watchUrl = "https://www.terabox.com/main?category=all&path=/abc.bin",
                directUrl = "https://dm-d.terabox.com/file/x?fid=1-123",
                fileId = "123",
            ),
        )
        val extra = buildMoveInVaultedExtra(
            encryptedMetadata = "ENCMETA",
            encryptedMimeType = "application/octet-stream",
            encryptedFileName = "abc.bin",
            copies = copies,
            vaultedAtIso = "2026-12-04T00:00:00Z",
        )
        val (sql, params) = buildMoveInMediaUpdate("gal-1", "abc.bin", extra)
        // the row keeps its id, takes the opaque name + the encrypted type
        assertTrue(sql.contains("file_name = \$2"))
        assertTrue(sql.contains("file_type = 'application/octet-stream'"))
        // the plaintext host columns are blanked
        assertTrue(sql.contains("pixvid_url = ''"))
        assertTrue(sql.contains("imgbb_url = ''"))
        assertTrue(sql.contains("filemoon_watch_url = ''"))
        assertTrue(sql.contains("udrop_watch_url = ''"))
        assertTrue(sql.contains("source_image_url = ''"))
        // the old host maps are stripped from extra_metadata
        assertTrue(sql.contains("- 'imageHosts'"))
        assertTrue(sql.contains("- 'videoHosts'"))
        assertTrue(sql.contains("where id = \$1"))
        assertEquals("gal-1", params[0].jsonPrimitive.content)
        assertEquals("abc.bin", params[1].jsonPrimitive.content)
        // the merged extra is the vaulted shape
        val merged = parse(params[2].jsonPrimitive.content)
        assertEquals(true, merged["isVaulted"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("ENCMETA", merged["encryptedMetadata"]?.jsonPrimitive?.content)
        assertEquals("abc.bin", merged["encryptedFileName"]?.jsonPrimitive?.content)
        assertEquals("terabox", merged["vaultHost"]?.jsonPrimitive?.content)
        assertEquals("2026-12-04T00:00:00Z", merged["vaultedAt"]?.jsonPrimitive?.content)
    }

    // -- move-in link --------------------------------------------------------

    @Test
    fun `move-in link blanks the plaintext link fields and encrypts metadata only`() {
        val (sql, params) = buildMoveInLinkUpdate("link-1", "ENCLINK", "2026-12-04T00:00:00Z")
        assertTrue(sql.contains("link_url = ''"))
        assertTrue(sql.contains("link_preview_image_url = ''"))
        assertTrue(sql.contains("favicon_url = ''"))
        assertTrue(sql.contains("page_title = ''"))
        assertTrue(sql.contains("source_page_url = ''"))
        // no blob, no opaque name — the file name column is untouched
        assertFalse(sql.contains("file_name"))
        val merged = parse(params[1].jsonPrimitive.content)
        assertEquals(true, merged["isVaulted"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("ENCLINK", merged["encryptedMetadata"]?.jsonPrimitive?.content)
        // the link metadata carries the URL + title, nothing else
        val meta = parse(buildVaultLinkMetadataJson(galleryLink()))
        assertEquals("link", meta["kind"]?.jsonPrimitive?.content)
        assertEquals(true, meta["isLink"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("https://example.com/article", meta["linkUrl"]?.jsonPrimitive?.content)
        assertEquals("A page", meta["pageTitle"]?.jsonPrimitive?.content)
    }

    // -- move-out ------------------------------------------------------------

    private fun restoredMeta(): RestoredPlaintext {
        val metaJson = buildVaultMetadataJson(
            kind = "video",
            isVideo = true,
            fileName = "clip.mp4",
            fileType = "video/mp4",
            sourcePageUrl = "https://example.com/p/1",
            creationDate = "2026-11-01T00:00:00Z",
            width = 640,
            height = 360,
            durationSec = 83.5,
        )
        return restoredPlaintextFromMetadata(parse(metaJson))
    }

    @Test
    fun `move-out restores the plaintext columns from the decrypted metadata`() {
        val restored = restoredMeta()
        assertEquals("clip.mp4", restored.fileName)
        assertEquals("video/mp4", restored.fileType)
        assertEquals("https://example.com/p/1", restored.sourcePageUrl)
        assertEquals("2026-11-01T00:00:00Z", restored.creationDate)
        assertEquals(640, restored.width)
        assertEquals(360, restored.height)
        assertEquals(83.5, restored.durationSec!!, 0.001)
        assertFalse(restored.isLink)
    }

    @Test
    fun `move-out clears every vault key and restores the columns`() {
        val (sql, params) = buildMoveOutUpdate("gal-1", restoredMeta(), "{}")
        // every vault key is stripped from extra_metadata
        for (vaultKey in VAULT_KEYS) {
            assertTrue("missing strip of $vaultKey", sql.contains("- '$vaultKey'"))
        }
        // the plaintext columns come back
        assertTrue(sql.contains("file_name = \$2"))
        assertTrue(sql.contains("page_title = \$3"))
        assertTrue(sql.contains("source_page_url = \$8"))
        assertTrue(sql.contains("creation_date = \$9"))
        assertTrue(sql.contains("width = \$10"))
        assertTrue(sql.contains("duration = \$12"))
        assertTrue(sql.contains("where id = \$1"))
        assertEquals("gal-1", params[0].jsonPrimitive.content)
        assertEquals("clip.mp4", params[1].jsonPrimitive.content)
        assertEquals("video/mp4", params[5].jsonPrimitive.content)
        assertEquals("https://example.com/p/1", params[7].jsonPrimitive.content)
        assertEquals("2026-11-01T00:00:00Z", params[8].jsonPrimitive.content)
        assertEquals(640, params[9].jsonPrimitive.content.toInt())
        assertEquals("83.5", params[11].jsonPrimitive.content)
        // tags ride as a JSON array for the array_agg restore
        assertTrue(params[4] is JsonArray)
        assertEquals("{}", params[16].jsonPrimitive.content)
    }

    @Test
    fun `move-out link metadata restores the link fields`() {
        val meta = parse(buildVaultLinkMetadataJson(galleryLink()))
        val restored = restoredPlaintextFromMetadata(meta)
        assertTrue(restored.isLink)
        assertEquals("https://example.com/article", restored.linkUrl)
        assertEquals("A page", restored.pageTitle)
        assertEquals("https://example.com/og.jpg", restored.linkPreviewImageUrl)
    }

    // -- restored host extra ---------------------------------------------------

    @Test
    fun `restored video nests terabox under videoHosts`() {
        val extra = parse(
            buildRestoredHostExtra(
                isVideo = true,
                terabox = com.imgvault.app.core.terabox.TeraBoxUploadResult(
                    path = "/clip.mp4",
                    fsId = "99",
                    dlink = "https://dm-d.terabox.com/file/x",
                    thumbUrl = "https://thumb/x.jpg",
                    sizeBytes = 1234L,
                ),
                imgbb = null,
            ),
        )
        assertEquals("99", extra["teraboxFsId"]?.jsonPrimitive?.content)
        assertEquals(
            "https://dm-d.terabox.com/file/x",
            extra["videoHosts"]?.jsonObject?.get("terabox")?.jsonObject?.get("directUrl")?.jsonPrimitive?.content,
        )
        assertNull(extra["imageHosts"])
    }

    @Test
    fun `restored image keeps both terabox and imgbb under imageHosts`() {
        val extra = parse(
            buildRestoredHostExtra(
                isVideo = false,
                terabox = com.imgvault.app.core.terabox.TeraBoxUploadResult(
                    path = "/pic.jpg",
                    fsId = "98",
                    dlink = "https://dm-d.terabox.com/file/y",
                    thumbUrl = "",
                    sizeBytes = 100L,
                ),
                imgbb = com.imgvault.app.data.upload.ImgbbUploadResult(
                    url = "https://i.ibb.co/pic.jpg",
                    deleteUrl = "https://ibb.co/del",
                    displayUrl = "https://i.ibb.co/pic.jpg",
                    thumbUrl = "https://i.ibb.co/thumb.jpg",
                ),
            ),
        )
        val hosts = extra["imageHosts"]!!.jsonObject
        assertTrue(hosts.containsKey("terabox"))
        assertTrue(hosts.containsKey("imgbb"))
        assertEquals(
            "https://i.ibb.co/pic.jpg",
            hosts["imgbb"]?.jsonObject?.get("url")?.jsonPrimitive?.content,
        )
        assertNull(extra["videoHosts"])
    }
}
