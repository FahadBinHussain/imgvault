package com.imgvault.app.ui.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the launch update check — the toggle gates it, the floor
 * surfaces on launch, and nothing opens when the build is current.
 * Pure decision, no manifest fetch, no PackageManager.
 */
class LaunchUpdateCheckTest {

    private fun manifest(
        versionCode: Int = 60,
        versionName: String = "1.0.60",
        available: Boolean = true,
        floor: Int = 0,
    ) = UpdateManifest(
        available = available,
        minSupportedVersionCode = floor,
        versionCode = versionCode,
        versionName = versionName,
    )

    @Test
    fun `toggle off skips the check even with a newer build and a floor`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = false,
            manifest = manifest(versionCode = 99, floor = 98),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.SkipDisabled)
    }

    @Test
    fun `below the floor is blocked even with no newer build`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = true,
            manifest = manifest(versionCode = 56, available = false, floor = 57),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.Blocked)
        assertEquals(56, (decision as LaunchUpdateDecision.Blocked).manifest.versionCode)
    }

    @Test
    fun `a floor equal to the installed build does not block`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = true,
            manifest = manifest(versionCode = 56, available = false, floor = 56),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.UpToDate)
    }

    @Test
    fun `a newer available build opens the update screen`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = true,
            manifest = manifest(versionCode = 60, versionName = "1.0.60"),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.Available)
        assertEquals("1.0.60", (decision as LaunchUpdateDecision.Available).manifest.versionName)
    }

    @Test
    fun `the same version is up to date`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = true,
            manifest = manifest(versionCode = 56, versionName = "1.0.55"),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.UpToDate)
    }

    @Test
    fun `a newer build the manifest does not offer is up to date`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = true,
            manifest = manifest(versionCode = 60, available = false),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.UpToDate)
    }

    @Test
    fun `the floor wins over a plain available update`() {
        val decision = decideUpdateOnLaunch(
            updateCheckEnabled = true,
            manifest = manifest(versionCode = 60, floor = 58),
            installedVersionCode = 56,
        )
        assertTrue(decision is LaunchUpdateDecision.Blocked)
    }
}
