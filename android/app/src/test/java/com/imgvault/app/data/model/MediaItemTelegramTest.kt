package com.imgvault.app.data.model

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the Telegram video link the grid reads: a sendVideo mp4 nests
 * its CDN hotlink under `extra_metadata.videoHosts.telegram`
 * (directUrl), and the player takes it — while a private channel's
 * post page stored as the direct link is skipped, exactly like the
 * extension's video link picker, so the player falls to a host with
 * real bytes instead of mounting an HTML page.
 */
class MediaItemTelegramTest {

    private fun telegramVideoItem(directUrl: String, teraboxDirectUrl: String = ""): MediaItem {
        val extra = buildJsonObject {
            putJsonObject("videoHosts") {
                putJsonObject("telegram") {
                    put("url", "https://t.me/mychannel/123")
                    put("watchUrl", "https://t.me/mychannel/123")
                    put("directUrl", directUrl)
                    put("fileId", "VID123")
                    put("messageId", "123")
                }
            }
            if (teraboxDirectUrl.isNotEmpty()) put("teraboxDirectUrl", teraboxDirectUrl)
        }
        return MediaItem(id = "android-share-1", isVideo = true, extra = extra)
    }

    @Test
    fun `telegram cdn hotlink plays`() {
        val item = telegramVideoItem("https://cdn1.telesco.pe/file/abc123.mp4")
        val link = item.displayVideo("telegram")
        assertEquals("https://cdn1.telesco.pe/file/abc123.mp4", link?.url)
        assertEquals("telegram", link?.sourceKey)
    }

    @Test
    fun `telegram post page as direct link does not play`() {
        val item = telegramVideoItem("https://t.me/c/3959088547/123")
        assertNull(item.displayVideo("telegram"))
    }

    @Test
    fun `post page falls through to a host with real bytes`() {
        val item = telegramVideoItem(
            directUrl = "https://t.me/c/3959088547/123",
            teraboxDirectUrl = "https://dl.terabox.com/file.mp4",
        )
        val link = item.displayVideo("telegram")
        assertEquals("https://dl.terabox.com/file.mp4", link?.url)
        assertEquals("terabox", link?.sourceKey)
    }

    @Test
    fun `telegram message id is carried for delete`() {
        val item = telegramVideoItem("https://cdn1.telesco.pe/file/abc123.mp4")
        assertEquals(listOf("123"), item.telegramMessageIds)
    }
}
