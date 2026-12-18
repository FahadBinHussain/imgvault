package com.imgvault.app.data.trash

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashLogicTest {

    private fun itemWithExtra(extraJson: String): MediaItem {
        val extra: JsonObject = Json.parseToJsonElement(extraJson).jsonObject
        return MediaItem(id = "x", extra = extra)
    }

    @Test
    fun `plain item is not a vault item`() {
        assertFalse(TrashLogic.wasVaultItem(MediaItem(id = "x")))
    }

    @Test
    fun `encrypted blob url marks a vault item`() {
        val item = itemWithExtra("""{"encryptedBlobUrl":"https://dm-d.terabox.com/file/abc"}""")
        assertTrue(TrashLogic.wasVaultItem(item))
    }

    @Test
    fun `wasVaulted flag marks a vault item`() {
        assertTrue(TrashLogic.wasVaultItem(itemWithExtra("""{"wasVaulted":true}""")))
    }

    @Test
    fun `hidden vaultMode marks a vault item`() {
        assertTrue(TrashLogic.wasVaultItem(itemWithExtra("""{"vaultMode":"hidden"}""")))
    }

    @Test
    fun `vaultedAt stamp marks a vault item`() {
        assertTrue(TrashLogic.wasVaultItem(itemWithExtra("""{"vaultedAt":"2026-11-30T00:00:00Z"}""")))
    }

    @Test
    fun `telegram ids come from both hosts plus the top level, distinct`() {
        val item = itemWithExtra(
            """{"imageHosts":{"telegram":{"url":"https://t.me/x/1","messageId":"111"}},
               "videoHosts":{"telegram":{"url":"https://t.me/x/2","messageId":"222"}},
               "telegramMessageId":111}""",
        )
        assertEquals(listOf("111", "222"), item.telegramMessageIds)
    }

    @Test
    fun `filemoon and udrop copies with no id are manual warnings`() {
        // parity #10/#11: a copy with NO identifiable id cannot be
        // deleted by API — warn loudly, row delete proceeds. (The
        // watch URLs here carry no filecode; uDrop URLs never do.)
        val item = MediaItem(
            id = "x",
            filemoonWatchUrl = "https://filemoon.example/watch",
            udropWatchUrl = "https://udrop.example/watch",
        )
        val plan = TrashLogic.hostPlan(item)
        assertNull(plan.filemoonFilecode)
        assertNull(plan.udropFileId)
        assertEquals(2, plan.manualWarnings.size)
        assertTrue(plan.manualWarnings[0].startsWith("Filemoon copy"))
        assertTrue(plan.manualWarnings[1].startsWith("uDrop copy"))
    }

    @Test
    fun `filemoon filecode comes from the stored fileId first`() {
        val item = itemWithExtra(
            """{"videoHosts":{"filemoon":{"watchUrl":"https://filemoon.sx/d/abc123","fileId":"stored42"}}}""",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals("stored42", plan.filemoonFilecode)
        assertTrue(plan.manualWarnings.isEmpty())
    }

    @Test
    fun `filemoon filecode parses from the watch url when none is stored`() {
        val item = MediaItem(
            id = "x",
            filemoonWatchUrl = "https://filemoon.sx/d/AbC123x",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals("AbC123x", plan.filemoonFilecode)
        assertTrue(plan.manualWarnings.isEmpty())
    }

    @Test
    fun `filemoon filecode parses from the embed url too`() {
        assertEquals(
            "zz99",
            TrashLogic.filemoonFilecodeFromUrls("", "https://filemoon.sx/e/zz99"),
        )
        assertEquals("", TrashLogic.filemoonFilecodeFromUrls("https://example.com/d/zz99", ""))
    }

    @Test
    fun `udrop file id comes from the stored fileId only`() {
        val item = itemWithExtra(
            """{"videoHosts":{"udrop":{"watchUrl":"https://www.udrop.com/watch/abc","fileId":"777"}}}""",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals("777", plan.udropFileId)
        assertTrue(plan.manualWarnings.isEmpty())
    }

    @Test
    fun `no filemoon or udrop copy plans nothing`() {
        val plan = TrashLogic.hostPlan(MediaItem(id = "x"))
        assertNull(plan.filemoonFilecode)
        assertNull(plan.udropFileId)
        assertTrue(plan.manualWarnings.isEmpty())
    }

    @Test
    fun `terabox link with no path, fs id or dlink warns`() {
        val item = itemWithExtra(
            """{"imageHosts":{"terabox":{"url":"https://terabox.example/watch"}}}""",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals(1, plan.manualWarnings.size)
        assertTrue(plan.manualWarnings[0].startsWith("TeraBox copy"))
    }

    @Test
    fun `terabox path needs no warning`() {
        val item = itemWithExtra("""{"teraboxPath":"/photo.jpg"}""")
        val plan = TrashLogic.hostPlan(item)
        assertEquals("/photo.jpg", plan.teraboxPath)
        assertTrue(plan.manualWarnings.isEmpty())
    }

    @Test
    fun `imgbb and pixvid delete urls land in the plan`() {
        val item = MediaItem(
            id = "x",
            imgbbDeleteUrl = "https://ibb.co/abc/def",
            pixvidDeleteUrl = "https://pixvid.org/delete/xyz",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals("https://ibb.co/abc/def", plan.imgbbDeleteUrl)
        assertEquals("https://pixvid.org/delete/xyz", plan.pixvidDeleteUrl)
    }

    @Test
    fun `vault blob host defaults to terabox when only the blob url is stored`() {
        val item = itemWithExtra("""{"encryptedBlobUrl":"https://dm-d.terabox.com/file/abc"}""")
        assertEquals("terabox", TrashLogic.hostPlan(item).vaultBlobHost)
    }

    @Test
    fun `manually deleted over-48h post releases the row on retry`() {
        // 1.0.50 (verify 3b): a >48h Telegram post the user deleted by
        // hand in the channel — the first permanent delete threw
        // CantDelete48h and the row stayed in trash; the retry answers
        // "message to delete not found", which maps to AlreadyGone, and
        // HostDeleter.deleteTelegramPost lets it through instead of
        // throwing, so the row delete goes ahead.
        assertEquals(
            TelegramDeleteOutcome.AlreadyGone,
            TrashLogic.classifyTelegramDelete(
                "Bad Request: message to delete not found",
            ),
        )
    }

    @Test
    fun `telegram not found releases the row`() {
        assertEquals(
            TelegramDeleteOutcome.AlreadyGone,
            TrashLogic.classifyTelegramDelete(
                "Bad Request: message to delete not found",
            ),
        )
    }

    @Test
    fun `telegram cant delete is the 48h window`() {
        assertEquals(
            TelegramDeleteOutcome.CantDelete48h,
            TrashLogic.classifyTelegramDelete(
                "Bad Request: message can't be deleted",
            ),
        )
    }

    @Test
    fun `telegram other errors fail`() {
        val outcome = TrashLogic.classifyTelegramDelete("Bad Request: chat not found")
        assertTrue(outcome is TelegramDeleteOutcome.Failed)
    }

    @Test
    fun `terabox errno 0 deletes and -9 is already gone`() {
        assertEquals(TeraBoxDeleteOutcome.Deleted, TrashLogic.classifyTeraBoxDelete(0))
        assertEquals(TeraBoxDeleteOutcome.AlreadyGone, TrashLogic.classifyTeraBoxDelete(-9))
        assertTrue(TrashLogic.classifyTeraBoxDelete(-6) is TeraBoxDeleteOutcome.Failed)
        assertTrue(TrashLogic.classifyTeraBoxDelete(null) is TeraBoxDeleteOutcome.Failed)
    }

    @Test
    fun `host plan carries every vault blob copy`() {
        // 1.0.46: a vault item saved with two legs (TeraBox + Telegram)
        // must delete BOTH — the old single-host plan orphaned the second.
        // The copy rows use the stored shape (buildVaultBlobCopy).
        val item = itemWithExtra(
            """{"isVaulted":true,"encryptedBlobUrl":"https://dm-d.terabox.com/file/abc","encryptedBlobHosts":[{"host":"terabox","encryptedBlobFileId":"123","encryptedBlobUrl":"https://dm-d.terabox.com/file/abc","encryptedBlobWatchUrl":"https://www.terabox.com/main?path=/abc"},{"host":"telegram","encryptedBlobMessageId":"456","encryptedBlobUrl":"https://t.me/k7/456"}]}""",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals(2, plan.vaultBlobCopies.size)
        assertEquals("terabox", plan.vaultBlobCopies[0].host)
        assertEquals("123", plan.vaultBlobCopies[0].encryptedBlobFileId)
        assertEquals("telegram", plan.vaultBlobCopies[1].host)
        assertEquals("456", plan.vaultBlobCopies[1].encryptedBlobMessageId)
    }

    @Test
    fun `legacy vault row without a copies list falls back to the single host`() {
        val item = itemWithExtra(
            """{"isVaulted":true,"encryptedBlobUrl":"https://dm-d.terabox.com/file/abc"}""",
        )
        val plan = TrashLogic.hostPlan(item)
        assertEquals(emptyList<com.imgvault.app.data.upload.VaultBlobCopy>(), plan.vaultBlobCopies)
        assertEquals("terabox", plan.vaultBlobHost)
        assertNull(plan.vaultBlobFsId)
        assertNull(plan.vaultBlobMessageId)
    }
}
