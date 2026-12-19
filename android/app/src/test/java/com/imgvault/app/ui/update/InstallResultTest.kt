package com.imgvault.app.ui.update

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    // The auto-install flow (2026-12-19): the session commits by itself
    // when the download lands, so the verdict rules matter more — a
    // dismissed prompt must land back on the Install button, never in a
    // relaunch loop and never on a dead-end failure.

    private val manifest = UpdateManifest(versionCode = 84, versionName = "1.0.83")
    private val apk = File("update-84.apk")
    private val installing = UpdateState.Installing(manifest, apk)

    @Test
    fun `pending user action stays on installing`() {
        assertNull(stateAfterInstallResult(installing, InstallResult(-1, null), "1.0.82"))
    }

    @Test
    fun `success lands on installed`() {
        val next = stateAfterInstallResult(installing, InstallResult(0, null), "1.0.82")
        assertEquals(UpdateState.Installed("1.0.82"), next)
    }

    @Test
    fun `dismissing the prompt returns to the install button`() {
        val next = stateAfterInstallResult(installing, InstallResult(3, null), "1.0.82")
        val ready = next as UpdateState.ReadyToInstall
        assertEquals(manifest, ready.manifest)
        assertEquals(apk, ready.apk)
        assertTrue(ready.notice.orEmpty().contains("dismissed"))
    }

    @Test
    fun `real failure names itself and keeps the apk for retry`() {
        val next = stateAfterInstallResult(
            installing,
            InstallResult(7, "INSTALL_FAILED_UPDATE_INCOMPATIBLE"),
            "1.0.82",
        )
        val failed = next as UpdateState.Failed
        assertTrue(failed.message.contains("STATUS_FAILURE_INCOMPATIBLE"))
        assertEquals(manifest, failed.manifest)
        assertEquals(apk, failed.apk)
    }

    @Test
    fun `aborted outside installing is still a named failure`() {
        val next = stateAfterInstallResult(UpdateState.Idle, InstallResult(3, null), "1.0.82")
        val failed = next as UpdateState.Failed
        assertTrue(failed.message.contains("STATUS_FAILURE_ABORTED"))
        assertNull(failed.apk)
    }
}
