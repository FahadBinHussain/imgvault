package com.imgvault.app.data.scene

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the scene viewer's fetch decisions (parity #2): fresh
 * TeraBox mint over the stored dlink, Telegram by file id, uDrop
 * link as-is, loud Missing when nothing fetchable was stored, and
 * the cache key / validation / eviction maths.
 */
class SceneViewerLogicTest {

    private fun extra(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    @Test
    fun `terabox scene mints fresh from sceneFiles file id and path`() {
        val item = MediaItem(
            id = "s1",
            kind = "scene",
            spzUrl = "https://d.terabox.com/file/expired-dlink",
            extra = extra(
                """{"teraboxPath":"/imgvault/scene.spz","sceneFiles":{"host":"terabox","terabox":{"spz":{"fileId":"12345"}}}}""",
            ),
        )
        assertEquals(
            SceneFetchPlan.TeraBoxFresh(fsId = "12345", path = "/imgvault/scene.spz"),
            sceneFetchPlan(item),
        )
    }

    @Test
    fun `terabox scene without handles falls back to stored dlink labelled`() {
        val item = MediaItem(
            id = "s2",
            kind = "scene",
            spzUrl = "https://d.terabox.com/file/only-link",
        )
        val plan = sceneFetchPlan(item)
        assertTrue(plan is SceneFetchPlan.DirectUrl)
        assertEquals("TeraBox", (plan as SceneFetchPlan.DirectUrl).hostLabel)
    }

    @Test
    fun `telegram scene reads back by file id, never the post page`() {
        val item = MediaItem(
            id = "s3",
            kind = "scene",
            spzUrl = "https://t.me/imgvault/42",
            extra = extra(
                """{"sceneFiles":{"host":"telegram","telegram":{"spz":{"fileId":"BQACAgQAAxk"}}}}""",
            ),
        )
        assertEquals(
            SceneFetchPlan.TelegramFile("BQACAgQAAxk"),
            sceneFetchPlan(item),
        )
    }

    @Test
    fun `telegram scene without file id is loud missing`() {
        val item = MediaItem(
            id = "s4",
            kind = "scene",
            spzUrl = "https://t.me/imgvault/42",
        )
        val plan = sceneFetchPlan(item)
        assertTrue(plan is SceneFetchPlan.Missing)
        assertTrue((plan as SceneFetchPlan.Missing).reason.contains("no file id"))
    }

    @Test
    fun `udrop scene fetches the stored file link as-is`() {
        val item = MediaItem(
            id = "s5",
            kind = "scene",
            spzUrl = "https://udrop.com/file/abc123",
        )
        assertEquals(
            SceneFetchPlan.DirectUrl("https://udrop.com/file/abc123", "uDrop"),
            sceneFetchPlan(item),
        )
    }

    @Test
    fun `telegram local spz path resolves by file id, never GETted raw`() {
        // extension/web rows store spz_url as /telegram-media/<fileId>
        val item = MediaItem(
            id = "s8",
            kind = "scene",
            spzUrl = "/telegram-media/BQACAgQAAxkBAAI?mt=model%2Fspz",
        )
        assertEquals(
            SceneFetchPlan.TelegramFile("BQACAgQAAxkBAAI"),
            sceneFetchPlan(item),
        )
    }

    @Test
    fun `telegram local spz path wins over another first host`() {
        // sceneFiles.host is the first landed copy; the stored spz_url
        // is the telegram copy — the relative path must not go to uDrop
        val item = MediaItem(
            id = "s9",
            kind = "scene",
            spzUrl = "/telegram-media/BQACAgQAAxkBAAJ",
            extra = extra(
                """{"sceneFiles":{"host":"udrop","udrop":{"spz":{"fileId":"u1"}},"telegram":{"spz":{"fileId":"BQACAgQAAxkBAAJ"}}}}""",
            ),
        )
        assertEquals(
            SceneFetchPlan.TelegramFile("BQACAgQAAxkBAAJ"),
            sceneFetchPlan(item),
        )
    }

    @Test
    fun `relative udrop path is never a direct url`() {
        val item = MediaItem(
            id = "s10",
            kind = "scene",
            spzUrl = "/file/abc123",
            extra = extra(
                """{"sceneFiles":{"host":"udrop","udrop":{"spz":{"fileId":"u1"}}}}""",
            ),
        )
        val plan = sceneFetchPlan(item)
        assertTrue(plan is SceneFetchPlan.Missing)
        assertTrue((plan as SceneFetchPlan.Missing).reason.contains("relative path"))
    }

    @Test
    fun `relative stored link falls through to a terabox copy`() {
        val item = MediaItem(
            id = "s11",
            kind = "scene",
            spzUrl = "/file/abc123",
            extra = extra(
                """{"teraboxPath":"/imgvault/scene.spz","sceneFiles":{"host":"udrop","udrop":{"spz":{"fileId":"u1"}},"terabox":{"spz":{"fileId":"999"}}}}""",
            ),
        )
        assertEquals(
            SceneFetchPlan.TeraBoxFresh(fsId = "999", path = "/imgvault/scene.spz"),
            sceneFetchPlan(item),
        )
    }

    @Test
    fun `scene with nothing stored is loud missing`() {
        val item = MediaItem(id = "s6", kind = "scene")
        assertTrue(sceneFetchPlan(item) is SceneFetchPlan.Missing)
    }

    @Test
    fun `cache name is stable per scene and changes with the link`() {
        val a = MediaItem(id = "s7", spzUrl = "https://udrop.com/file/a", spzFileSize = 100)
        val b = MediaItem(id = "s7", spzUrl = "https://udrop.com/file/a", spzFileSize = 100)
        val c = MediaItem(id = "s7", spzUrl = "https://udrop.com/file/b", spzFileSize = 100)
        assertEquals(sceneCacheFileName(a), sceneCacheFileName(b))
        assertTrue(sceneCacheFileName(a) != sceneCacheFileName(c))
        assertTrue(sceneCacheFileName(a).endsWith(".spz"))
    }

    @Test
    fun `byte validation names html, tiny and size mismatch`() {
        val splatHead = byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00)
        assertNull(sceneBytesFailure(30_000_000, splatHead, 30_000_000))
        assertTrue(
            sceneBytesFailure(30_000_000, "<html>login</html>".toByteArray(), null)!!
                .contains("HTML"),
        )
        assertTrue(sceneBytesFailure(12, splatHead, null)!!.contains("12 bytes"))
        assertTrue(
            sceneBytesFailure(999_999, splatHead, 30_000_000)!!
                .contains("wrong file"),
        )
    }

    @Test
    fun `eviction is oldest first and never the just-opened scene`() {
        val entries = listOf(
            SceneCacheEntry("old.spz", 300, modifiedAt = 1),
            SceneCacheEntry("mid.spz", 300, modifiedAt = 2),
            SceneCacheEntry("new.spz", 300, modifiedAt = 3),
        )
        assertEquals(
            listOf("old.spz"),
            sceneCacheEvictions(entries, capBytes = 700, keepName = "new.spz"),
        )
        // a single scene over the cap stays; everything else goes
        assertEquals(
            listOf("old.spz", "mid.spz"),
            sceneCacheEvictions(entries, capBytes = 100, keepName = "new.spz"),
        )
        assertEquals(
            emptyList<String>(),
            sceneCacheEvictions(entries, capBytes = 900, keepName = "new.spz"),
        )
    }

    @Test
    fun `config passes through when it parses, unreadable is named`() {
        val good = MediaItem(id = "s8", configJson = """{"scale":2.5}""")
        assertEquals("""{"scale":2.5}""", sceneConfigJson(good))
        assertFalse(sceneConfigUnreadable(good))

        val none = MediaItem(id = "s9", configJson = "")
        assertNull(sceneConfigJson(none))
        assertFalse(sceneConfigUnreadable(none))

        val broken = MediaItem(id = "s10", configJson = "{not json")
        assertNull(sceneConfigJson(broken))
        assertTrue(sceneConfigUnreadable(broken))
    }
}
