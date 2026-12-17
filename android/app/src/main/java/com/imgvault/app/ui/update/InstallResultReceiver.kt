package com.imgvault.app.ui.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow

/** what the system installer said */
data class InstallResult(
    val status: Int,
    val message: String?,
) {
    val succeeded: Boolean
        get() = status == PackageInstaller.STATUS_SUCCESS

    /** the installer is waiting for the user to confirm — NOT a failure */
    val pendingUserAction: Boolean
        get() = status == PackageInstaller.STATUS_PENDING_USER_ACTION
}

/** the installer's status code as its name, so a failure says which failure */
fun installStatusName(status: Int): String = when (status) {
    PackageInstaller.STATUS_SUCCESS -> "STATUS_SUCCESS"
    PackageInstaller.STATUS_PENDING_USER_ACTION -> "STATUS_PENDING_USER_ACTION"
    PackageInstaller.STATUS_FAILURE -> "STATUS_FAILURE"
    PackageInstaller.STATUS_FAILURE_BLOCKED -> "STATUS_FAILURE_BLOCKED"
    PackageInstaller.STATUS_FAILURE_ABORTED -> "STATUS_FAILURE_ABORTED"
    PackageInstaller.STATUS_FAILURE_INVALID -> "STATUS_FAILURE_INVALID"
    PackageInstaller.STATUS_FAILURE_CONFLICT -> "STATUS_FAILURE_CONFLICT"
    PackageInstaller.STATUS_FAILURE_STORAGE -> "STATUS_FAILURE_STORAGE"
    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "STATUS_FAILURE_INCOMPATIBLE"
    else -> "STATUS_UNKNOWN"
}

/**
 * The failure text the update screen shows. It always carries the status
 * NAME and the installer's own message — a bare "(status -1)" hid that -1
 * is STATUS_PENDING_USER_ACTION (the confirmation prompt), not a failure
 * at all (2026-12-17, the first real OTA attempt).
 */
fun installFailureMessage(status: Int, message: String?): String =
    "The system installer did not install the update " +
        "(${installStatusName(status)}, status $status)" +
        (message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ".")

/**
 * Receives the result of the system install prompt.
 *
 * The install is never silent: committing a session makes the installer
 * answer STATUS_PENDING_USER_ACTION (-1) with the confirmation prompt in
 * [Intent.EXTRA_INTENT], and THIS receiver has to launch that prompt —
 * nothing shows it for us. Dropping it (the old behaviour) meant no prompt
 * ever appeared and the UI reported the -1 as a failure. The final verdict
 * (installed, cancelled, failed) arrives as a second broadcast.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "installer status=${installStatusName(status)} ($status) message=$message")

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = confirmationIntent(intent)
            if (confirm == null) {
                // fail loudly: the installer wants confirmation but sent no
                // prompt to show — naming that beats a spinner forever
                results.tryEmit(
                    InstallResult(
                        PackageInstaller.STATUS_FAILURE,
                        "The installer asked for confirmation but sent no prompt to show.",
                    ),
                )
                return
            }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(confirm)
        }
        results.tryEmit(InstallResult(status, message))
    }

    private fun confirmationIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    companion object {
        private const val TAG = "ImgVaultUpdate"
        val results = MutableSharedFlow<InstallResult>(extraBufferCapacity = 8)
    }
}
