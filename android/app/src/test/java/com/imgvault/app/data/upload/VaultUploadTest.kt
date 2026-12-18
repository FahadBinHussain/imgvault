package com.imgvault.app.data.upload

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the vault upload's pure half (1.0.46): which hosts take the
 * blob, the stored copy rows, the encrypted payload and the row's
 * extra_metadata. No vault key, no host, no Neon — the shape is
 * pinned here so a drift from the extension's
 * `buildVaultEncryptedPayload` / `buildVaultBlobCopy` fails loudly.
 */
class VaultUploadTest {

    private fun parse(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject

    // -- legs -----------------------------------------------------------

    @Test
    fun `terabox is always a leg`() {
        assertEquals(listOf("terabox"), vaultUploadLegs(false, 1_000L))
    }

    @Test
    fun `telegram joins when a token is set and the blob fits the 20 MB cap`() {
        assertEquals(listOf("terabox", "telegram"), vaultUploadLegs(true, 20L * 1024 * 1024))
    }

    @Test
    fun `telegram is skipped when the blob is over the 20 MB read-back cap`() {
        assertEquals(listOf("terabox"), vaultUploadLegs(true, 20L * 1024 * 1024 + 1))
    }

    @Test
    fun `telegram is skipped without a token even for a tiny blob`() {
        assertEquals(listOf("terabox"), vaultUploadLegs(false, 100L))
    }

    // -- copy rows ------------------------------------------------------

    @Test
    fun `terabox copy keeps the watch url and the fs id`() {
        val copy = buildVaultBlobCopy(
            host = "terabox",
            watchUrl = "https://www.terabox.com/main?category=all&path=/abc.bin",
            directUrl = "https://dm-d.terabox.com/file/x?fid=1-123",
            fileId = "123",
        )
        assertEquals("terabox", copy.host)
        assertEquals("https://www.terabox.com/main?category=all&path=/abc.bin", copy.encryptedBlobUrl)
        assertEquals("123", copy.encryptedBlobFileId)
        assertEquals("", copy.encryptedBlobMessageId)
    }

    @Test
    fun `telegram copy takes the direct url plus file and message ids`() {
        val copy = buildVaultBlobCopy(
            host = "telegram",
            watchUrl = "https://t.me/c/1/2",
            directUrl = "/telegram-media/abc",
            fileId = "abc",
            messageId = "42",
        )
        assertEquals("telegram", copy.host)
        assertEquals("/telegram-media/abc", copy.encryptedBlobUrl)
        assertEquals("abc", copy.encryptedBlobFileId)
        assertEquals("42", copy.encryptedBlobMessageId)
    }

    // -- payload --------------------------------------------------------

    private fun tbCopy() = buildVaultBlobCopy(
        host = "terabox",
        watchUrl = "https://www.terabox.com/main?category=all&path=/abc.bin",
        directUrl = "https://dm-d.terabox.com/file/x",
        fileId = "111",
    )

    private fun tgCopy() = buildVaultBlobCopy(
        host = "telegram",
        watchUrl = "",
        directUrl = "",
        fileId = "file-9",
        messageId = "7",
    )

    @Test
    fun `payload mirrors the first copy top level and lists every copy`() {
        val payload = buildVaultEncryptedPayload(
            copies = listOf(tbCopy(), tgCopy()),
            encryptedMetadata = "ENCMETA",
            encryptedMimeType = "application/octet-stream",
            encryptedFileName = "abc.bin",
        )
        assertEquals("https://www.terabox.com/main?category=all&path=/abc.bin", payload.encryptedBlobUrl)
        assertEquals("111", payload.encryptedBlobFileId)
        assertEquals("terabox", payload.vaultHost)
        assertEquals(listOf("terabox", "telegram"), payload.vaultHosts)
        assertEquals(2, payload.encryptedBlobHosts.size)
        assertEquals("ENCMETA", payload.encryptedMetadata)
        assertEquals("abc.bin", payload.encryptedFileName)
    }

    @Test
    fun `payload with no copies falls back to the terabox default`() {
        val payload = buildVaultEncryptedPayload(
            copies = emptyList(),
            encryptedMetadata = "ENCMETA",
            encryptedMimeType = "",
            encryptedFileName = "abc.bin",
        )
        assertEquals("", payload.encryptedBlobUrl)
        assertEquals("terabox", payload.vaultHost)
        assertTrue(payload.vaultHosts.isEmpty())
        assertEquals("application/octet-stream", payload.encryptedMimeType)
    }

    // -- metadata + extra JSON ------------------------------------------

    @Test
    fun `vault metadata json carries the plaintext fields`() {
        val json = parse(
            buildVaultMetadataJson(
                kind = "video",
                isVideo = true,
                fileName = "reel.mp4",
                fileType = "video/mp4",
                sourcePageUrl = "https://www.facebook.com/reel/123",
                creationDate = "2026-12-02T00:00:00Z",
                width = 320,
                height = 240,
                durationSec = 3.0,
            ),
        )
        assertEquals("video", json["kind"]?.jsonPrimitive?.content)
        assertEquals(true, json["isVideo"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("reel.mp4", json["fileName"]?.jsonPrimitive?.content)
        assertEquals("https://www.facebook.com/reel/123", json["sourcePageUrl"]?.jsonPrimitive?.content)
        assertEquals(320, json["width"]?.jsonPrimitive?.content?.toInt())
        assertEquals(3.0, json["duration"]?.jsonPrimitive?.content?.toDouble() ?: 0.0, 0.001)
    }

    @Test
    fun `vault metadata json writes nulls for unknown dimensions`() {
        val json = parse(
            buildVaultMetadataJson(
                kind = "image",
                isVideo = false,
                fileName = "pic.jpg",
                fileType = "image/jpeg",
                sourcePageUrl = "",
                creationDate = null,
                width = null,
                height = null,
                durationSec = null,
            ),
        )
        assertTrue(json["width"]?.toString() == "null")
        assertTrue(json["duration"]?.toString() == "null")
    }

    @Test
    fun `vault metadata json carries the picked tags inside the encryption`() {
        // parity #8: sheet tags ride in the encrypted metadata,
        // normalized like everywhere else — never a plaintext column
        val json = parse(
            buildVaultMetadataJson(
                kind = "image",
                isVideo = false,
                fileName = "pic.jpg",
                fileType = "image/jpeg",
                sourcePageUrl = "",
                creationDate = null,
                width = null,
                height = null,
                durationSec = null,
                tags = listOf(" cat ", "Cat", "dhaka"),
            ),
        )
        assertEquals(
            listOf("cat", "dhaka"),
            json["tags"]?.jsonArray?.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `vault metadata json without a pick keeps empty tags`() {
        val json = parse(
            buildVaultMetadataJson(
                kind = "image",
                isVideo = false,
                fileName = "pic.jpg",
                fileType = "image/jpeg",
                sourcePageUrl = "",
                creationDate = null,
                width = null,
                height = null,
                durationSec = null,
            ),
        )
        assertEquals(emptyList<String>(), json["tags"]?.jsonArray?.map { it.jsonPrimitive.content })
    }

    @Test
    fun `vaulted extra json marks the row vaulted with every copy`() {
        val payload = buildVaultEncryptedPayload(
            copies = listOf(tbCopy(), tgCopy()),
            encryptedMetadata = "ENCMETA",
            encryptedMimeType = "application/octet-stream",
            encryptedFileName = "abc.bin",
        )
        val json = parse(buildVaultedExtraJson(payload, "2026-12-02T00:00:00Z"))
        assertEquals(true, json["isVaulted"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals("hidden", json["vaultMode"]?.jsonPrimitive?.content)
        assertEquals("2026-12-02T00:00:00Z", json["vaultedAt"]?.jsonPrimitive?.content)
        assertEquals("ENCMETA", json["encryptedMetadata"]?.jsonPrimitive?.content)
        assertEquals("abc.bin", json["encryptedFileName"]?.jsonPrimitive?.content)
        assertEquals("111", json["encryptedBlobFileId"]?.jsonPrimitive?.content)
        val hosts = json["encryptedBlobHosts"]?.jsonArray.orEmpty()
        assertEquals(2, hosts.size)
        assertEquals("telegram", (hosts[1] as JsonObject)["host"]?.jsonPrimitive?.content)
        assertEquals("7", (hosts[1] as JsonObject)["encryptedBlobMessageId"]?.jsonPrimitive?.content)
        assertEquals(listOf("terabox", "telegram"), json["vaultHosts"]?.jsonArray?.map { it.jsonPrimitive.content })
    }

    // -- parsing the copies back ----------------------------------------

    @Test
    fun `copies parse back out of extra metadata`() {
        val payload = buildVaultEncryptedPayload(
            copies = listOf(tbCopy(), tgCopy()),
            encryptedMetadata = "ENCMETA",
            encryptedMimeType = "application/octet-stream",
            encryptedFileName = "abc.bin",
        )
        val extra = parse(buildVaultedExtraJson(payload, "2026-12-02T00:00:00Z"))
        val copies = parseVaultBlobCopies(extra)
        assertEquals(2, copies.size)
        assertEquals("terabox", copies[0].host)
        assertEquals("111", copies[0].encryptedBlobFileId)
        assertEquals("telegram", copies[1].host)
        assertEquals("file-9", copies[1].encryptedBlobFileId)
        assertEquals("7", copies[1].encryptedBlobMessageId)
    }

    @Test
    fun `copies parse skips entries with no host and non-json cells`() {
        val extra = parse(
            """{"encryptedBlobHosts":[{"host":"","encryptedBlobUrl":"x"},{"host":"terabox","encryptedBlobFileId":"5"},"junk"]}""",
        )
        val copies = parseVaultBlobCopies(extra)
        assertEquals(1, copies.size)
        assertEquals("terabox", copies[0].host)
        assertEquals("5", copies[0].encryptedBlobFileId)
    }

    @Test
    fun `copies parse is empty without the list`() {
        assertTrue(parseVaultBlobCopies(parse("""{"isVaulted":true}""")).isEmpty())
        assertFalse(parseVaultBlobCopies(parse("""{"encryptedBlobHosts":"not json"}""")).isNotEmpty())
    }
}
