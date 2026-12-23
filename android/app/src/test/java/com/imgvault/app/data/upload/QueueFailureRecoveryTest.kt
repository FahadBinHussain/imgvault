package com.imgvault.app.data.upload

import com.imgvault.app.core.terabox.TeraBoxWriteRetry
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
    fun missingFileMessageNamesRecovery() {
        assertTrue(missingQueuedFileMessage(true).contains("re-downloads"))
        assertTrue(missingQueuedFileMessage(false).contains("no shared link"))
    }
}
