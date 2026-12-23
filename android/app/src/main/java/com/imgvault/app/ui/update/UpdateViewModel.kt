package com.imgvault.app.ui.update

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.imgvault.app.core.ServiceLocator
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** what the update screen shows */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState

    /**
     * The server names no newer build. Carries what the SERVER said and
     * when it was asked — never just the installed version dressed up as
     * "the newest published build" (2026-12-23: a stale manifest made
     * that sentence a lie five checks in a row).
     */
    data class UpToDate(
        val installedVersionName: String,
        val installedVersionCode: Long,
        val serverVersionName: String,
        val serverVersionCode: Int,
        val checkedAtMs: Long,
    ) : UpdateState

    /** a newer build exists */
    data class Available(val manifest: UpdateManifest) : UpdateState

    /** the server refuses the installed build — the update is mandatory */
    data class Blocked(val manifest: UpdateManifest, val installedVersionCode: Long) : UpdateState

    data class Downloading(val manifest: UpdateManifest, val progress: Float?) : UpdateState

    /**
     * Downloaded and verified. Normally only a pass-through: the install
     * session commits by itself the moment the download lands (the user's
     * order, 2026-12-19 — no extra tap before the system prompt). This
     * state is what the screen rests on when the auto-launch could not run
     * (install permission missing) or the user dismissed the system
     * prompt — the Install button here re-triggers it, and [notice] says
     * why it is waiting.
     */
    data class ReadyToInstall(
        val manifest: UpdateManifest,
        val apk: File,
        val notice: String? = null,
    ) : UpdateState

    /** the system installer is showing its prompt */
    data class Installing(val manifest: UpdateManifest, val apk: File) : UpdateState

    data class Installed(val versionName: String) : UpdateState

    /**
     * A loud failure. When the downloaded APK is still on disk it rides
     * along so the screen can offer Install again without re-downloading.
     */
    data class Failed(
        val message: String,
        val manifest: UpdateManifest? = null,
        val apk: File? = null,
    ) : UpdateState
}

/**
 * What an installer verdict does to the screen. Pure so the rules are
 * pinned by tests:
 *  - STATUS_PENDING_USER_ACTION is the normal path (the receiver launched
 *    the confirmation prompt) — stay on Installing, return null
 *  - success lands on Installed
 *  - the user dismissing the prompt (STATUS_FAILURE_ABORTED) returns to
 *    ReadyToInstall with the Install button — never an auto-relaunch loop,
 *    and never a dead-end failure for a choice the user made on purpose
 *  - every other failure names itself and keeps the APK for a retry
 */
fun stateAfterInstallResult(
    current: UpdateState,
    result: InstallResult,
    installedVersionName: String,
): UpdateState? {
    val installing = current as? UpdateState.Installing
    return when {
        result.pendingUserAction -> null
        result.succeeded -> UpdateState.Installed(installedVersionName)
        result.status == android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED &&
            installing != null -> UpdateState.ReadyToInstall(
            installing.manifest,
            installing.apk,
            notice = "You dismissed the system install prompt, so nothing was " +
                "installed. Tap Install the update when you are ready — the " +
                "prompt will not reopen by itself.",
        )
        else -> UpdateState.Failed(
            installFailureMessage(result.status, result.message),
            installing?.manifest,
            installing?.apk,
        )
    }
}

/**
 * The self-update flow.
 *
 * The server owns the floor: when the manifest's `minSupportedVersionCode`
 * is above the installed build, the app is REFUSED — the update screen goes
 * into [UpdateState.Blocked] and the only way out is the new build. The floor
 * is never derived from the build being published.
 */
class UpdateViewModel(application: Application) : AndroidViewModel(application) {

    private val updateService = UpdateService(ServiceLocator.http)
    private val installer = ApkInstaller(application, ServiceLocator.http)

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _installed = MutableStateFlow(installedVersion())
    val installed: StateFlow<InstalledVersion> = _installed.asStateFlow()

    init {
        viewModelScope.launch {
            InstallResultReceiver.results.collect { result ->
                // STATUS_PENDING_USER_ACTION (-1) is the normal path: the
                // receiver has launched the system confirmation prompt and
                // the final verdict arrives as another broadcast — stay on
                // Installing. (Treating -1 as a failure was the 2026-12-17
                // bug: the prompt never launched and the screen said
                // "did not go through (status -1)".) Dismissing the prompt
                // (ABORTED) returns to the Install button; other failures
                // name themselves. Rules pinned in stateAfterInstallResult.
                stateAfterInstallResult(_state.value, result, _installed.value.versionName)
                    ?.let { _state.value = it }
            }
        }
    }

    fun check() {
        _state.value = UpdateState.Checking
        viewModelScope.launch {
            try {
                val manifest = updateService.fetch()
                val current = _installed.value
                when {
                    manifest.hasFloor && manifest.minSupportedVersionCode > current.code -> {
                        _state.value = UpdateState.Blocked(manifest, current.code)
                    }
                    manifest.available && manifest.versionCode > current.code -> {
                        _state.value = UpdateState.Available(manifest)
                    }
                    else -> {
                        _state.value = UpdateState.UpToDate(
                            installedVersionName = current.versionName,
                            installedVersionCode = current.code,
                            serverVersionName = manifest.versionName,
                            serverVersionCode = manifest.versionCode,
                            checkedAtMs = System.currentTimeMillis(),
                        )
                    }
                }
            } catch (error: Exception) {
                _state.value = UpdateState.Failed(
                    error.message ?: "The update check failed for an unknown reason",
                )
            }
        }
    }

    fun download() {
        val manifest = when (val current = _state.value) {
            is UpdateState.Available -> current.manifest
            is UpdateState.Blocked -> current.manifest
            else -> return
        }
        _state.value = UpdateState.Downloading(manifest, 0f)
        viewModelScope.launch {
            try {
                val apk = installer.download(manifest) { progress ->
                    _state.value = UpdateState.Downloading(manifest, progress)
                }
                // The install prompt opens by itself the moment the
                // download is verified — no intermediate tap (the user's
                // order, 2026-12-19). The system confirmation is still
                // his to give; only the button before it is gone. If the
                // auto-launch cannot run or he dismisses the prompt, the
                // screen rests on ReadyToInstall with the Install button.
                beginInstall(manifest, apk, automatic = true)
            } catch (error: Exception) {
                _state.value = UpdateState.Failed(
                    error.message ?: "The update download failed for an unknown reason",
                )
            }
        }
    }

    /** the Install button: from ReadyToInstall, or retrying a failure */
    fun install() {
        when (val current = _state.value) {
            is UpdateState.ReadyToInstall ->
                beginInstall(current.manifest, current.apk, automatic = false)
            is UpdateState.Failed -> {
                val manifest = current.manifest ?: return
                val apk = current.apk ?: return
                beginInstall(manifest, apk, automatic = false)
            }
            else -> return
        }
    }

    /**
     * Commit the install session. Runs automatically once when a download
     * lands, and again only when the user taps Install — a dismissed
     * prompt never relaunches itself.
     */
    private fun beginInstall(manifest: UpdateManifest, apk: File, automatic: Boolean) {
        val context = getApplication<Application>()
        if (!context.packageManager.canRequestPackageInstalls()) {
            // The app declares REQUEST_INSTALL_PACKAGES, but that is only the
            // declaration — the user still has to turn on "Install unknown
            // apps" for ImgVault in system Settings. Without it the
            // PackageInstaller session is refused and the button looks dead.
            // Say so out loud. The automatic path must not yank him into
            // system Settings unasked, so it rests on ReadyToInstall with
            // the reason; his own tap on Install opens that exact page.
            val message = "ImgVault is not allowed to install apps yet. Turn on " +
                "\"Install unknown apps\" for ImgVault in system Settings, " +
                "then tap Install again."
            if (automatic) {
                _state.value = UpdateState.ReadyToInstall(manifest, apk, notice = message)
                return
            }
            _state.value = UpdateState.Failed(message, manifest, apk)
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return
        }
        _state.value = UpdateState.Installing(manifest, apk)
        viewModelScope.launch {
            val result = installer.install(apk)
            result.onFailure { error ->
                // the APK stays on disk, so the failure screen can offer
                // Install again without re-downloading
                _state.value = UpdateState.Failed(
                    error.message ?: "The update could not be handed to the system installer",
                    manifest,
                    apk,
                )
            }
            // on success the result arrives through InstallResultReceiver
        }
    }

    fun refreshInstalledVersion() {
        _installed.value = installedVersion()
    }

    private fun installedVersion(): InstalledVersion {
        val context = getApplication<Application>()
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            InstalledVersion(info.versionName.orEmpty(), code)
        } catch (error: PackageManager.NameNotFoundException) {
            throw UpdateManifestException(
                "The installed package could not be read: ${error.message}",
                error,
            )
        }
    }
}

data class InstalledVersion(val versionName: String, val code: Long)

/**
 * The honest up-to-date line: what the server said, what is installed,
 * and when the check ran. Pure so tests pin it.
 */
fun upToDateMessage(state: UpdateState.UpToDate, checkedAtText: String): String =
    "Checked at $checkedAtText — the server's newest build is " +
        "${state.serverVersionName} (${state.serverVersionCode}) and you " +
        "have ${state.installedVersionName} (${state.installedVersionCode})."
