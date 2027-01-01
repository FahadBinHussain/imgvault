package com.imgvault.app.data.upload

import com.imgvault.app.core.terabox.TeraBoxWriteRetry
import com.imgvault.app.core.terabox.TB_STALL_TIMEOUT_MS
import com.imgvault.app.core.terabox.teraBoxStalled
import com.imgvault.app.core.terabox.teraBoxWriteError
import com.imgvault.app.core.terabox.teraBoxWriteRetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Queue failure recovery (1.0.94): precreate shapes + missing payload. */
class QueueFailureRecoveryTest {

    @Test
    fun tokenShapedPrecreateRefreshesOnce() {
        assertEquals(
            TeraBoxWriteRetry.REFRESH_TOKEN,
            teraBoxWriteRetry(true, 4000023, "need verify"),
        )
        assertEquals(
            TeraBoxWriteRetry.REFRESH_TOKEN,
            teraBoxWriteRetry(true, -6, ""),
        )
        assertEquals(
            TeraBoxWriteRetry.REFRESH_TOKEN,
            teraBoxWriteRetry(true, 31066, "invalid token"),
        )
    }

    @Test
    fun transientPrecreateRetriesWithBackoff() {
        assertEquals(TeraBoxWriteRetry.TRANSIENT, teraBoxWriteRetry(false, null, ""))
        assertEquals(TeraBoxWriteRetry.TRANSIENT, teraBoxWriteRetry(true, -1, ""))
        assertEquals(
            TeraBoxWriteRetry.TRANSIENT,
            teraBoxWriteRetry(true, 31034, "system busy, try again later"),
        )
    }

    @Test
    fun permanentPrecreateFailsLoudlyAtOnce() {
        assertEquals(TeraBoxWriteRetry.NONE, teraBoxWriteRetry(true, 0, ""))
        assertEquals(
            TeraBoxWriteRetry.NONE,
            teraBoxWriteRetry(true, 31061, "file name invalid"),
        )
    }

    @Test
    fun workerRetryCoversPrecreateShapes() {
        assertTrue(isRetryableUploadError("No host copy landed — TeraBox: TeraBox precreate failed (errno 4000023)"))
        assertTrue(isRetryableUploadError("TeraBox create got no answer."))
        assertTrue(isRetryableUploadError("connection reset"))
        assertFalse(isRetryableUploadError("File is over the host cap"))
        assertFalse(isRetryableUploadError("Secret Vault is locked"))
    }

    @Test
    fun stallWatchdogDecision() {
        assertFalse(teraBoxStalled(0L, 10_000_000L))
        assertFalse(teraBoxStalled(1_000L, 1_000L + TB_STALL_TIMEOUT_MS - 1))
        assertTrue(teraBoxStalled(1_000L, 1_000L + TB_STALL_TIMEOUT_MS))
    }

    @Test
    fun writeErrorNamesTheFix() {
        assertTrue(teraBoxWriteError("precreate", 4000023, "need verify").contains("CAPTCHA"))
        assertTrue(teraBoxWriteError("precreate", -6, "").contains("not logged in"))
        assertTrue(teraBoxWriteError("create", 31061, "bad name").contains("errno 31061"))
    }

    @Test
    fun workerRetryStalledYesCaptchaNo() {
        assertTrue(isRetryableUploadError("TeraBox upload stalled at 0% — no progress for 60s"))
        assertFalse(isRetryableUploadError(teraBoxWriteError("precreate", 4000023, "need verify")))
        assertFalse(isRetryableUploadError(teraBoxWriteError("precreate", -6, "")))
    }

    @Test
    fun missingFileMessageNamesRecovery() {
        assertTrue(missingQueuedFileMessage(true).contains("re-downloads"))
        assertTrue(missingQueuedFileMessage(false).contains("no shared link"))
    }

    @Test
    fun payloadDropsOnlyWhenHostCopyLanded() {
        assertTrue(shouldDropPayloadAfterUpload(true))
        assertFalse(shouldDropPayloadAfterUpload(false))
    }

    @Test
    fun extractionFailureNamesEveryMethod() {
        val msg = extractionFailureMessage(
            host = "www.facebook.com",
            ytDlpReason = "no video/media extractor matched this page",
            plainReason = "no meta image on the fetched page",
            renderedReason = "rendered page could not open — the app is not in the foreground; open ImgVault and tap Retry",
        )
        assertTrue(msg.contains("yt-dlp (no video/media extractor"))
        assertTrue(msg.contains("plain page fetch (no meta image"))
        assertTrue(msg.contains("rendered page (rendered page could not open"))
        // foreground-unavailable needs the user, never a worker spin
        assertFalse(isRetryableUploadError(msg))
    }
}
