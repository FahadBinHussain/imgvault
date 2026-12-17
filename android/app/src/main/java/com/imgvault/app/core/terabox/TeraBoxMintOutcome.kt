package com.imgvault.app.core.terabox

/**
 * The result of minting a fresh TeraBox thumbnail / download link.
 *
 * The old mint calls returned `String?`, so EVERY failure — no cookie,
 * a dead session, TeraBox's security-verification gate, the file being
 * gone, a network drop — collapsed into the same null, and the gallery
 * tile could only say "TeraBox refresh failed". That names nothing and
 * tells the user nothing he can act on. A mint now either succeeds with
 * the url or fails with the REAL reason, in words short enough for a
 * gallery tile, plus two flags the tile acts on:
 *
 * - [Failed.needsLogin]: the session itself is dead (or was never set
 *   up). Only signing in again (Settings → TeraBox) fixes it.
 * - [Failed.needsVerify]: TeraBox answered errno 4000023 ("need
 *   verify") — the stored jsToken/page context is stale. A headless
 *   WebView page-context refresh (TeraBoxSessionRefresher) usually
 *   heals this with no user action, as long as the session cookie
 *   (ndus) is still alive.
 */
sealed interface TeraBoxMintOutcome {
    data class Success(val url: String) : TeraBoxMintOutcome

    data class Failed(
        /** tile-ready reason, never a bare errno or a generic label */
        val message: String,
        val errno: Int? = null,
        val needsLogin: Boolean = false,
        val needsVerify: Boolean = false,
    ) : TeraBoxMintOutcome
}

/**
 * Map a TeraBox API errno to the reason the tile shows. Semantics are
 * the ones measured in this codebase (extension + Android):
 * -6 = user not logged in, 4000023 = security verification required
 * (stale jsToken/page context, or a captcha gate), -9 = the path does
 * not exist on the account. Anything else keeps its errno AND the
 * server's own errmsg — never a generic "refresh failed".
 */
fun teraBoxErrnoFailure(errno: Int?, errmsg: String? = null): TeraBoxMintOutcome.Failed {
    val server = errmsg?.trim().orEmpty()
    return when (errno) {
        -6 -> TeraBoxMintOutcome.Failed(
            message = "TeraBox login expired (errno -6) — log in again in Settings",
            errno = errno,
            needsLogin = true,
        )
        4000023 -> TeraBoxMintOutcome.Failed(
            message = "TeraBox security verification required (errno 4000023) — log in again in Settings",
            errno = errno,
            needsVerify = true,
        )
        -9 -> TeraBoxMintOutcome.Failed(
            message = "File no longer on TeraBox (errno -9)",
            errno = errno,
        )
        null -> TeraBoxMintOutcome.Failed(
            message = if (server.isNotEmpty()) {
                "TeraBox error: $server"
            } else {
                "TeraBox answered without an errno — tap Retry"
            },
            errno = null,
        )
        else -> TeraBoxMintOutcome.Failed(
            message = if (server.isNotEmpty()) {
                "TeraBox error (errno $errno): $server"
            } else {
                "TeraBox error (errno $errno) — tap Retry"
            },
            errno = errno,
        )
    }
}

/** no session cookie stored at all — the user never logged in / pasted one */
fun teraBoxNoCookieFailure(): TeraBoxMintOutcome.Failed = TeraBoxMintOutcome.Failed(
    message = "TeraBox not logged in — log in in Settings",
    needsLogin = true,
)

/**
 * No jsToken could be obtained. The token (~12h) is the perishable
 * part; the session cookie (ndus) is durable for days and the headless
 * WebView refresher normally renews the token by itself. Reaching here
 * means that renewal also failed, so the session is dead or gated —
 * signing in again is the fix, not a new cookie every day.
 */
fun teraBoxNoTokenFailure(): TeraBoxMintOutcome.Failed = TeraBoxMintOutcome.Failed(
    message = "TeraBox session expired — log in again in Settings",
    needsLogin = true,
    needsVerify = true,
)

/** the listing succeeded and the file is simply not on the account */
fun teraBoxFileGoneFailure(): TeraBoxMintOutcome.Failed = TeraBoxMintOutcome.Failed(
    message = "File no longer on TeraBox",
)

/**
 * When both the thumbnail mint and the direct-link mint fail, show the
 * most actionable reason: a dead session / verification gate first
 * (it explains both), then a gone file, then whatever came first.
 */
fun pickMintFailure(
    failures: List<TeraBoxMintOutcome.Failed>,
): TeraBoxMintOutcome.Failed? =
    failures.firstOrNull { it.needsLogin || it.needsVerify }
        ?: failures.firstOrNull { it.errno == -9 || it.message.startsWith("File no longer") }
        ?: failures.firstOrNull()

/**
 * A mint that threw instead of answering. The exception class rides
 * along — "crashed: The composition…" named nothing; the class is
 * what tells a cancellation apart from a parse failure at a glance.
 * Cancellation itself never reaches here: callers use
 * runCatchingCancellable, which rethrows it.
 */
fun teraBoxMintCrashFailure(error: Throwable): TeraBoxMintOutcome.Failed =
    TeraBoxMintOutcome.Failed(
        message = "TeraBox refresh crashed (${error.javaClass.simpleName}): " +
            "${error.message ?: "unknown error"} — tap Retry",
    )
