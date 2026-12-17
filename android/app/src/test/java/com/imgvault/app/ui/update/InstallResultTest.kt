package com.imgvault.app.ui.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the installer-status handling. The 2026-12-17 OTA failure: the
 * installer answered STATUS_PENDING_USER_ACTION (-1) with the confirmation
 * prompt, the app never launched the prompt, and the screen reported
 * "did not go through (status -1)". -1 is the normal path, never a failure,
 * and every real failure names itself.
 */
class InstallResultTest {

    @Test
    fun `minus one is pending user action, not a failure`() {
        val result = InstallResult(status = -1, message = null)
        assertTrue(result.pendingUserAction)
        assertFalse(result.succeeded)
        assertEquals("STATUS_PENDING_USER_ACTION", installStatusName(-1))
    }

    @Test
    fun `every installer status has its real name`() {
        assertEquals("STATUS_SUCCESS", installStatusName(0))
        assertEquals("STATUS_FAILURE", installStatusName(1))
        assertEquals("STATUS_FAILURE_BLOCKED", installStatusName(2))
        assertEquals("STATUS_FAILURE_ABORTED", installStatusName(3))
        assertEquals("STATUS_FAILURE_INVALID", installStatusName(4))
        assertEquals("STATUS_FAILURE_CONFLICT", installStatusName(5))
        assertEquals("STATUS_FAILURE_STORAGE", installStatusName(6))
        assertEquals("STATUS_FAILURE_INCOMPATIBLE", installStatusName(7))
        assertEquals("STATUS_UNKNOWN", installStatusName(99))
    }

    @Test
    fun `failure text carries the status name and the installer message`() {
        val text = installFailureMessage(7, "INSTALL_FAILED_UPDATE_INCOMPATIBLE")
        assertTrue(text.contains("STATUS_FAILURE_INCOMPATIBLE"))
        assertTrue(text.contains("status 7"))
        assertTrue(text.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
    }

    @Test
    fun `failure text without an installer message still names the status`() {
        val text = installFailureMessage(3, null)
        assertTrue(text.contains("STATUS_FAILURE_ABORTED"))
        assertTrue(text.endsWith("."))
    }

    @Test
    fun `blank installer message is not appended`() {
        val text = installFailureMessage(1, "  ")
        assertTrue(text.contains("STATUS_FAILURE"))
        assertTrue(text.endsWith("."))
    }
}
