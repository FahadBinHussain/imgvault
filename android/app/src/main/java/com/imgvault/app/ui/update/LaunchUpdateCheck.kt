package com.imgvault.app.ui.update

/**
 * The update check on launch — the pure decision, so the unit tests
 * pin it without a manifest fetch or a PackageManager.
 *
 * The rule (PLAN.md Phase 0, finally honoured): when the stored
 * `updateCheckEnabled` toggle is on, the app asks the release
 * manifest on launch and opens the Update screen when a newer build
 * exists — or when the installed build is below the server's floor.
 * When the toggle is off, no manifest is fetched at all and nothing
 * opens: the Update screen is the only check. A fetch failure is
 * not a decision — the caller logs it loudly and carries on, the
 * app must never fail to start because the manifest was unreachable.
 * The floor check runs first, exactly like [UpdateViewModel.check]:
 * a below-floor build is refused, not merely outdated.
 */
sealed interface LaunchUpdateDecision {
    /** the toggle is off — do not even fetch the manifest. */
    data object SkipDisabled : LaunchUpdateDecision

    /** no newer build, and the installed build is above the floor. */
    data object UpToDate : LaunchUpdateDecision

    /** a newer build exists — open the Update screen. */
    data class Available(val manifest: UpdateManifest) : LaunchUpdateDecision

    /** the server refuses the installed build — open the Update screen, blocked. */
    data class Blocked(val manifest: UpdateManifest) : LaunchUpdateDecision
}

fun decideUpdateOnLaunch(
    updateCheckEnabled: Boolean,
    manifest: UpdateManifest,
    installedVersionCode: Long,
): LaunchUpdateDecision {
    if (!updateCheckEnabled) return LaunchUpdateDecision.SkipDisabled
    return when {
        manifest.hasFloor && manifest.minSupportedVersionCode > installedVersionCode ->
            LaunchUpdateDecision.Blocked(manifest)
        manifest.available && manifest.versionCode > installedVersionCode ->
            LaunchUpdateDecision.Available(manifest)
        else -> LaunchUpdateDecision.UpToDate
    }
}
