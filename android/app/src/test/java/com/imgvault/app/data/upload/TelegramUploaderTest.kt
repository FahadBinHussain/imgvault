package com.imgvault.app.data.upload

import com.imgvault.app.data.trash.TelegramDeleteOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Bot API `deleteMessage` answer parse (1.0.50) — the hop
 * between the wire and `TrashLogic.classifyTelegramDelete`. The
 * "message to delete not found" body is the 48h retry-release path.
 */
class TelegramUploaderTest {

    @Test
    fun `ok answer deletes`() {
        assertEquals(
            TelegramDeleteOutcome.Deleted,
            parseDeleteMessageResponse("""{"ok":true,"result":true}"""),
        )
    }

    @Test
    fun `manually deleted post releases the row on retry`() {
        // a >48h post the user deleted by hand in the channel: the first
        // delete threw CantDelete48h and the row stayed in trash; the
        // retry answers exactly this, maps to AlreadyGone, and
        // HostDeleter lets the row delete go ahead.
        assertEquals(
            TelegramDeleteOutcome.AlreadyGone,
            parseDeleteMessageResponse(
                """{"ok":false,"error_code":400,"description":"Bad Request: message to delete not found"}""",
            ),
        )
    }

    @Test
    fun `cant delete is the 48h window`() {
        assertEquals(
            TelegramDeleteOutcome.CantDelete48h,
            parseDeleteMessageResponse(
                """{"ok":false,"error_code":400,"description":"Bad Request: message can't be deleted"}""",
            ),
        )
    }

    @Test
    fun `other bot errors fail`() {
        val outcome = parseDeleteMessageResponse(
            """{"ok":false,"error_code":400,"description":"Bad Request: chat not found"}""",
        )
        assertTrue(outcome is TelegramDeleteOutcome.Failed)
    }

    @Test
    fun `non-json answer fails loudly`() {
        val outcome = parseDeleteMessageResponse("<html>not json</html>")
        assertTrue(outcome is TelegramDeleteOutcome.Failed)
    }
}
