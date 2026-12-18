package com.imgvault.app.data.backup

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupExportTest {

    private fun row(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `export envelope mirrors the extension shape`() {
        val payload = buildBackupExport(
            mediaItems = listOf(row("""{"id":"a","page_title":"Photo"}""")),
            collections = listOf(row("""{"id":"c1","name":"Trip"}""")),
            shareLinks = emptyList(),
            startedAt = "2026-12-18T00:00:00Z",
            exportedAt = "2026-12-18T00:00:01Z",
        )
        assertEquals("1", payload["backupVersion"]!!.jsonPrimitive.content)
        assertEquals("neon-android", payload["source"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("media_items", "collections", "share_links"),
            payload["rootCollectionsAttempted"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val collections = payload["collections"]!!.jsonArray.map { it.jsonObject }
        assertEquals("media_items", collections[0]["path"]!!.jsonPrimitive.content)
        assertEquals("1", collections[0]["documentCount"]!!.jsonPrimitive.content)
        assertTrue(payload["errors"]!!.jsonArray.isEmpty())
        assertTrue(payload["excluded"]!!.jsonArray.isNotEmpty())
    }

    @Test
    fun `secrets tokens delete urls and vault envelopes never export`() {
        val payload = buildBackupExport(
            mediaItems = listOf(
                row(
                    """
                    {
                      "id": "a",
                      "imgbb_delete_url": "https://ibb.co/delete-secret",
                      "extra_metadata": "{\"encryptedMetadata\":\"ciphertext\",\"imageHosts\":{\"imgbb\":{\"url\":\"https://i.ibb.co/a.jpg\",\"deleteUrl\":\"https://ibb.co/delete-secret\"}},\"telegramMessageId\":\"42\"}"
                    }
                    """.trimIndent(),
                ),
            ),
            collections = emptyList(),
            shareLinks = listOf(
                row(
                    """{"id":"s1","image_id":"a","token":"share-secret","image_data":"{\"pageTitle\":\"Photo\",\"imgbbDeleteUrl\":\"https://ibb.co/delete-secret\"}"}""",
                ),
            ),
            startedAt = "2026-12-18T00:00:00Z",
            exportedAt = "2026-12-18T00:00:01Z",
        ).toString()
        assertTrue(payload.contains("https://i.ibb.co/a.jpg"))
        assertFalse(payload.contains("delete-secret"))
        assertFalse(payload.contains("share-secret"))
        assertFalse(payload.contains("ciphertext"))
        assertFalse(payload.contains("telegramMessageId"))
    }

    @Test
    fun `neon text cells become json values`() {
        val clean = sanitizeBackupRow(
            row(
                """{"id":"a","is_video":"t","file_size":"1234","duration":"4.5","tags":"[\"trip\"]"}""",
            ),
        )
        assertEquals("true", clean["is_video"]!!.jsonPrimitive.content)
        assertEquals("1234", clean["file_size"]!!.jsonPrimitive.content)
        assertEquals("4.5", clean["duration"]!!.jsonPrimitive.content)
        assertEquals("trip", clean["tags"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun `backup filename is timestamped json`() {
        assertTrue(backupFileName(0).matches(Regex("^imgvault-backup-\\d{8}-\\d{6}\\.json$")))
    }

    @Test
    fun `vault config system row never exports`() {
        val payload = buildBackupExport(
            mediaItems = listOf(
                row(
                    """{"id":"__imgvault_secret_vault_config","extra_metadata":"{\"systemType\":\"secretVaultConfig\",\"salt\":\"salt-secret\",\"wrappedMasterKey\":\"wrapped-secret\"}"}""",
                ),
                row("""{"id":"a","page_title":"Photo"}"""),
            ),
            collections = emptyList(),
            shareLinks = emptyList(),
            startedAt = "2026-12-18T00:00:00Z",
            exportedAt = "2026-12-18T00:00:01Z",
        ).toString()
        assertTrue(payload.contains("Photo"))
        assertFalse(payload.contains("salt-secret"))
        assertFalse(payload.contains("wrapped-secret"))
        assertFalse(payload.contains("secretVaultConfig"))
    }
}
