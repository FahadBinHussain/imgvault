package com.imgvault.app.core.terabox

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.imgvault.app.core.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Keeps the TeraBox session alive the way TeraBox itself does.
 *
 * TeraBox stores its session as a durable cookie (bduss/ndus, good for
 * days) and a perishable jsToken (~12h), and its own app + extension
 * refresh the token in a real browser — the extension with a hidden tab,
 * the app with its login WebView. A plain HTTP fetch of the homepage is
 * dead: TeraBox gates scripted clients (redirect to /simple-verify, 8 KB
 * stripped page) even with a valid cookie.
 *
 * This refresher is the app's hidden tab: a headless WebView (never
 * attached to a window) that loads the TeraBox homepage with the stored
 * session cookie, reads window.jsToken + the fresh cookie out of it, and
 * stores both. The gallery calls it when the stored jsToken is stale, so
 * the user never has to paste a token or log in again — the session
 * refreshes itself every time the gallery opens with an old token.
 *
 * The WebView must be created on the main thread, and it needs an
 * Activity context. The cookie is seeded into CookieManager first: the
 * Settings-pasted cookie never reached the WebView's own cookie jar, so
 * without seeding the homepage would load logged-out (no jsToken).
 * Seeding + loading the HOMEPAGE is safe — the 1.0.16 captcha loop came
 * from seeding + loading the LOGIN page, which is a different flow.
 */
class TeraBoxSessionRefresher(
    private val settings: SettingsRepository,
) {
    private val tag = "ImgVault"

    /** one headless WebView at a time — a gallery full of stale tiles
     *  must not spawn a refresh per tile (1.0.63) */
    private val refreshMutex = Mutex()

    companion object {
        private const val HOMEPAGE = "https://www.terabox.com/"
        private const val TIMEOUT_MS = 30_000L
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }

    /**
     * Refresh the jsToken (+ cookie) via a headless WebView.
     * Returns true when a fresh token (>= 10 chars) was captured and stored.
     * Returns false when there is no stored cookie to refresh with, the
     * page had no token, or the load timed out — the caller keeps the old
     * token / falls back to the paste field, and the failure is loud in
     * logcat, never silent.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun refresh(context: Context): Boolean = refreshMutex.withLock {
        // A tile that queued behind another tile's refresh finds the
        // page context already fresh — no second WebView load needed.
        // (bdstoken counts: the upload path refreshes for it even when
        // the jsToken is fresh, so a fresh token alone must not skip.)
        if (!needsPageContext(11L * 60 * 60 * 1000)) return@withLock true
        refreshLocked(context)
    }

    /**
     * Forced refresh (1.0.94): a write op was rejected with a
     * token-shaped errno even though the stored page context looked
     * fresh — the staleness gate must not skip the renewal.
     */
    suspend fun refreshForce(context: Context): Boolean = refreshMutex.withLock {
        refreshLocked(context)
    }

    private suspend fun refreshLocked(context: Context): Boolean {
        val cookie = settings.teraboxCookie?.trim().orEmpty()
        if (cookie.isEmpty() || !cookie.contains("ndus=")) {
            Log.w(tag, "terabox session refresh: no stored cookie, cannot refresh")
            return false
        }
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val webView = WebView(context)
                    // A never-attached WebView never loads (onPageFinished
                    // never fires) — attach it invisibly to the Activity
                    // decor view so the page actually runs (1.0.27 trap).
                    val activity = context as? Activity
                    val decor = activity?.window?.decorView as? ViewGroup
                    val attachParams = ViewGroup.LayoutParams(1, 1)
                    webView.visibility = View.INVISIBLE
                    decor?.addView(webView, attachParams)
                    val detach = {
                        runCatching { decor?.removeView(webView) }
                        runCatching { webView.destroy() }
                    }
                    cont.invokeOnCancellation { detach() }
                    // Seed the stored session cookie so the homepage
                    // loads logged-in (with window.jsToken).
                    CookieManager.getInstance().setAcceptCookie(true)
                    // Seed the SANITIZED cookie (same dedupe + g_state drop as
                    // TeraBoxClient): the raw Edge string carries duplicate
                    // names and g_state, which loop the homepage into
                    // ERR_TOO_MANY_REDIRECTS (same trap as 1.0.16).
                    val byName = linkedMapOf<String, String>()
                    cookie.split(";").forEach { part ->
                        val q = part.trim()
                        val eq = q.indexOf("=")
                        if (eq > 0) {
                            val name = q.substring(0, eq).trim()
                            if (name.isNotEmpty() && name != "g_state") {
                                byName[name] = q.substring(eq + 1).trim()
                            }
                        }
                    }
                    // setCookie is ASYNC: loading the page before the jar
                    // has the cookies loads it logged-out (no jsToken).
                    // The setCookie callback is unreliable (may never fire,
                    // and it trips StrictMode disk reads) — fire-and-forget
                    // the seeds, flush, then load.
                    // Seed for BOTH hosts: a host-only cookie set for
                    // www.terabox.com is not sent to dm.terabox.com, and
                    // the homepage redirects there — without the cookie it
                    // bounces back, ERR_TOO_MANY_REDIRECTS (1.0.29 trap).
                    val hosts = listOf(
                        "https://www.terabox.com",
                        "https://dm.terabox.com",
                        "https://terabox.com",
                    )
                    byName.forEach { (n, v) ->
                        hosts.forEach { host ->
                            CookieManager.getInstance()
                                .setCookie(host, "$n=$v")
                        }
                    }
                    CookieManager.getInstance().flush()
                    // Settings + client BEFORE loadUrl: loadUrl first
                    // loads with JS disabled, so window.jsToken is never
                    // set (the 1.0.28 "homepage had no jsToken" trap).
                    webView.settings.javaScriptEnabled = true
                    webView.settings.domStorageEnabled = true
                    webView.settings.userAgentString = DESKTOP_UA
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)
                            // window.jsToken is set by page JS after load;
                            // read it 2s later, not at the finish instant.
                            view.postDelayed({
                                val freshCookie = CookieManager.getInstance()
                                    .getCookie("https://www.terabox.com").orEmpty()
                                // The page context for WRITE ops: jsToken +
                                // bdstoken + dp-logid, the same three the
                                // extension scrapes from /main (1.0.38).
                                // Read-only /api/list works with jsToken
                                // alone, but precreate/create reject calls
                                // without bdstoken (errno 4000023).
                                // A raw string: the JS regexes keep their
                                // single backslashes (\s = whitespace), no
                                // Kotlin escaping to get wrong.
                                val pageCtxJs = """
                                    (function(){var h=document.documentElement?document.documentElement.outerHTML:'';
                                    var js=window.jsToken||'';
                                    if(!js){var m=h.match(/fn\("([A-Za-z0-9]{10,})"\)/);if(m)js=m[1];}
                                    var bd=(h.match(/"bdstoken"\s*:\s*"([^"]+)"/)||[])[1]||(window.templateData&&window.templateData.bdstoken)||(window.locals&&window.locals.bdstoken)||'';
                                    var dp=(h.match(/dp-logid[=:]([^&"'<>\s]+)/)||[])[1]||(window.templateData&&window.templateData['dp-logid'])||'';
                                    return JSON.stringify({jsToken:js,bdstoken:bd,dpLogid:dp});})()
                                """.trimIndent()
                                view.evaluateJavascript(pageCtxJs) { raw ->
                                // evaluateJavascript hands back a JSON-encoded
                                // string: decode the outer layer, then parse
                                // the inner object.
                                val ctx = runCatching {
                                    val inner = Json.decodeFromString<String>(raw ?: "\"\"")
                                    Json.parseToJsonElement(inner).jsonObject
                                }.getOrNull()
                                val token = ctx?.get("jsToken")?.jsonPrimitive?.content.orEmpty()
                                val bdstoken = ctx?.get("bdstoken")?.jsonPrimitive?.content.orEmpty()
                                val dpLogid = ctx?.get("dpLogid")?.jsonPrimitive?.content.orEmpty()
                                var ok = false
                                if (token.length >= 10) {
                                    CoroutineScope(Dispatchers.IO).launch {
                                        settings.teraboxJsToken = token
                                        settings.teraboxJsTokenAtMs =
                                            System.currentTimeMillis()
                                        if (bdstoken.isNotEmpty()) {
                                            settings.teraboxBdstoken = bdstoken
                                        }
                                        if (dpLogid.isNotEmpty()) {
                                            settings.teraboxDpLogid = dpLogid
                                        }
                                        if (freshCookie.contains("ndus=")) {
                                            settings.teraboxCookie = freshCookie
                                        }
                                    }
                                    Log.i(
                                        tag,
                                        "terabox session refresh: fresh jsToken captured" +
                                            if (bdstoken.isNotEmpty()) " + bdstoken" else " (no bdstoken on page)",
                                    )
                                    ok = true
                                } else {
                                    Log.w(
                                        tag,
                                        "terabox session refresh: homepage had no jsToken",
                                    )
                                }
                                    detach()
                                    if (cont.isActive) cont.resume(ok)
                                }
                            }, 2000)
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: android.webkit.WebResourceRequest?,
                            error: android.webkit.WebResourceError?,
                        ) {
                            super.onReceivedError(view, request, error)
                            Log.w(
                                tag,
                                "terabox session refresh: page error ${error?.description}",
                            )
                            detach()
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    webView.loadUrl(HOMEPAGE)
                }
            }
        } ?: run {
            Log.w(tag, "terabox session refresh: timed out after ${TIMEOUT_MS}ms")
            false
        }
    }

    /** True when the stored jsToken is older than [maxAgeMs] (or missing). */
    fun isTokenStale(maxAgeMs: Long): Boolean {
        val token = settings.teraboxJsToken?.trim().orEmpty()
        if (token.length < 10) return true
        val at = settings.teraboxJsTokenAtMs
        if (at <= 0) return true
        return System.currentTimeMillis() - at > maxAgeMs
    }

    /**
     * True when an upload would go out without the page context it needs:
     * no bdstoken was ever scraped, or the jsToken is stale. The upload
     * modal calls [refresh] first in that case (foreground, has an
     * Activity for the WebView) so the worker starts with a fresh
     * jsToken + bdstoken instead of failing precreate with 4000023.
     */
    fun needsPageContext(maxAgeMs: Long): Boolean {
        if (settings.teraboxBdstoken?.trim().orEmpty().isEmpty()) return true
        return isTokenStale(maxAgeMs)
    }
}
