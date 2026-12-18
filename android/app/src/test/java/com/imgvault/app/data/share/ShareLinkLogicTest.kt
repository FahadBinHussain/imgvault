package com.imgvault.app.data.share

import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLinkLogicTest {

    private fun extra(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `token is 32 lowercase hex chars like web`() {
        repeat(20) {
            assertTrue(newShareToken().matches(Regex("^[0-9a-f]{32}$")))
        }
    }

    @Test
    fun `share keys match the web route`() {
        assertEquals("item-1", shareKey(ShareScope.ITEM, itemId = "item-1"))
        assertEquals(
            "collection:c1:video",
            shareKey(ShareScope.COLLECTION, collectionId = "c1", filter = "video"),
        )
        assertEquals("filter:all", shareKey(ShareScope.FILTER, filter = "all"))
    }

    @Test
    fun `audio and scene filters refuse instead of widening to all`() {
        assertThrows(ImgVaultException::class.java) { requireShareFilter("audio") }
        assertThrows(ImgVaultException::class.java) { requireShareFilter("scene") }
        assertEquals("image", requireShareFilter(" Image "))
    }

    @Test
    fun `public url derives from the update manifest origin`() {
        assertEquals(
            "https://imgvaultt.vercel.app/share/abc",
            publicShareUrl("abc"),
        )
    }

    @Test
    fun `sole web user resolves and ambiguous owners refuse`() {
        assertEquals("u1", resolveShareOwnerId(listOf("u1", "u1")))
        assertThrows(ImgVaultException::class.java) { resolveShareOwnerId(emptyList()) }
        val error = assertThrows(ImgVaultException::class.java) {
            resolveShareOwnerId(listOf("u1", "u2"))
        }
        assertTrue(error.message!!.contains("2 web users"))
    }

    @Test
    fun `item payload strips delete urls host ids and ai everywhere`() {
        val item = MediaItem(
            id = "item-1",
            kind = "image",
            pageTitle = "Photo",
            imgbbUrl = "https://i.ibb.co/a.jpg",
            imgbbDeleteUrl = "https://ibb.co/delete-secret",
            pixvidDeleteUrl = "https://pixvid.example/delete-secret",
            extra = extra(
                """
                {
                  "ai": {"label": "x"},
                  "imageHosts": {
                    "imgbb": {"url": "https://i.ibb.co/a.jpg", "deleteUrl": "https://ibb.co/delete-secret"}
                  },
                  "videoHosts": {
                    "telegram": {"url": "https://t.me/x/1", "messageId": "42", "fileId": "file-secret"}
                  }
                }
                """.trimIndent(),
            ),
        )
        val payload = shareItemPayload(item).toString()
        assertTrue(payload.contains("https://i.ibb.co/a.jpg"))
        assertFalse(payload.contains("delete-secret"))
        assertFalse(payload.contains("file-secret"))
        assertFalse(
            sanitizeShareObject(extra("""{"encryptedMetadata":"ciphertext"}"""))
                .toString().contains("ciphertext"),
        )
        assertFalse(payload.contains("\"ai\""))
        assertFalse(payload.contains("messageId"))
    }

    @Test
    fun `vaulted system and trashed items refuse to share`() {
        assertThrows(ImgVaultException::class.java) {
            shareItemPayload(MediaItem(id = "__imgvault_config"))
        }
        assertThrows(ImgVaultException::class.java) {
            shareItemPayload(
                MediaItem(id = "x", extra = extra("""{"isVaulted":true}""")),
            )
        }
        assertThrows(ImgVaultException::class.java) {
            shareItemPayload(MediaItem(id = "x", deletedAt = "2026-12-18"))
        }
    }

    @Test
    fun `album payload has the web shape and visible items only`() {
        val payload = shareAlbumPayload(
            scope = ShareScope.COLLECTION,
            filter = "image",
            collectionId = "c1",
            collectionName = "Trip",
            items = listOf(
                MediaItem(id = "a", kind = "image", pageTitle = "A"),
                MediaItem(id = "b", kind = "video", isVideo = true, pageTitle = "B"),
                MediaItem(id = "c", kind = "image", deletedAt = "2026-12-18"),
            ),
        )
        assertEquals("album", payload["shareType"]!!.jsonPrimitive.content)
        assertEquals("collection", payload["scope"]!!.jsonPrimitive.content)
        assertEquals("Trip", payload["title"]!!.jsonPrimitive.content)
        assertEquals("1", payload["itemCount"]!!.jsonPrimitive.content)
        assertEquals(1, payload["items"]!!.jsonArray.size)
    }

    @Test
    fun `empty album refuses loudly`() {
        val error = assertThrows(ImgVaultException::class.java) {
            shareAlbumPayload(
                ShareScope.FILTER,
                "video",
                null,
                null,
                listOf(MediaItem(id = "a", kind = "image")),
            )
        }
        assertTrue(error.message!!.contains("No shareable items"))
    }

    @Test
    fun `list payload title subtitle and previews read the snapshot`() {
        val payload = shareAlbumPayload(
            ShareScope.FILTER,
            "all",
            null,
            null,
            listOf(
                MediaItem(id = "a", kind = "image", imgbbThumbUrl = "https://i.ibb.co/t.jpg"),
                MediaItem(id = "b", kind = "video", isVideo = true),
            ),
        )
        assertEquals("Shared gallery", sharePayloadTitle(payload))
        assertEquals("2 items · 1 images · 1 videos · 0 links", sharePayloadSubtitle(payload))
        assertEquals(listOf("https://i.ibb.co/t.jpg"), sharePayloadPreviewUrls(payload))
    }

    @Test
    fun `share sql is owner scoped and token free in list shape`() {
        assertTrue(ShareLinksRepository.LIST_SQL.contains("user_id = ${'$'}1::uuid"))
        assertTrue(ShareLinksRepository.REVOKE_SQL.contains("revoked_at is null"))
        assertTrue(ShareLinksRepository.REVOKE_ITEM_SQL.contains("image_data::jsonb"))
    }
}
