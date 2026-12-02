package com.imgvault.app.data.upload

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.imgvault.app.data.ImgVaultException
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.coroutines.resume

/**
 * Reel / page extraction (1.0.41, PLAN.md Phase 3).
 *
 * A shared reel is only a LINK — there is no file to upload. This turns
 * the link into a file, then the normal upload path (TeraBox via
 * WorkManager) takes it, so a share goes straight to an upload with no
 * modal wait. Facebook-first, per PLAN.md §7.2: the V1 method is WebView
 * extraction, not a server — no new infra, no yt-dlp binary on the phone.
 *
 * Two methods, in order — and both are labelled by what they are, never a
 * silent fallback:
 * 1. plain HTTP: GET the page with a desktop UA (+ the Facebook /
 *    Instagram cookies from the app's WebView jar when the user has
 *    logged in there) and parse the direct video URL out of the HTML
 *    (`og:video`, Facebook's `playable_url` / `browser_native_hd_url`,
 *    a plain `<video src>`). Fast, no WebView, works for public reels.
 * 2. WebView: load the page in an attached invisible WebView (same
 *    traps as TeraBoxSessionRefresher — it MUST be attached, settings +
 *    client BEFORE loadUrl) and read the `<video>` src / page JSON out
 *    of the live DOM. This is the one that works for login-gated reels,
 *    once the user has logged into Facebook in Settings.
 *
 * Anything else fails LOUDLY, naming the site and what to do: a login
 * wall says to log into Facebook in Settings and re-share; a page with
 * no video at all (YouTube, TikTok, a plain article) says extraction is
 * not built for that site and to share the file itself.
 */
class ReelExtractor(
    private val context: Context,
    private val http: OkHttpClient,
) {
    private val tag = "ImgVault"

    companion object {
        private const val TIMEOUT_MS = 30_000L
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }

    /**
     * Extract the shared link into a downloaded file in the queue dir.
     * Returns the file. Throws [ImgVaultException] with a loud,
     * actionable reason when nothing can be extracted.
     */
    suspend fun extract(item: QueuedUpload): File {
        val pageUrl = extractFirstUrl(item.sourceText)
            ?: throw ImgVaultException(
                "This share has no link in it — share the reel / page link itself, " +
                    "not a caption without one.",
            )
        val site = siteName(pageUrl)
        Log.d(tag, "reel extraction: $site $pageUrl")
        val cookies = withContext(Dispatchers.Main) {
            runCatching { CookieManager.getInstance().getCookie(pageUrl).orEmpty() }.getOrDefault("")
        }
        // Method 1: plain HTTP + HTML parse.
        val httpHit = try {
            fetchVideoUrlByHttp(pageUrl, cookies)
        } catch (e: LoginWallException) {
            throw ImgVaultException(
                "This $site reel needs a Facebook login to see the video — " +
                    "log in to Facebook in Settings, then share the reel again.",
            )
        }
        if (httpHit != null) {
            Log.d(tag, "reel extraction: direct video URL found by HTTP ($site)")
            return downloadVideo(httpHit.videoUrl, pageUrl, cookies, item, httpHit.title)
        }
        // Method 2: live WebView DOM.
        val domHit = extractFromWebView(pageUrl)
        if (domHit != null) {
            Log.d(tag, "reel extraction: direct video URL found in WebView ($site)")
            return downloadVideo(domHit.videoUrl, pageUrl, cookies, item, domHit.title)
        }
        val loginHint = if (site == "Facebook") {
            "it may need a Facebook login (log in in Settings and share it again), or "
        } else ""
        throw ImgVaultException(
            "No video found on this $site page — ${loginHint}the page has no direct " +
                "video (reel extraction is not built for this site yet). " +
                "Share the video file itself instead.",
        )
    }

    /** The page redirected to a login wall — no video HTML to parse at all. */
    private class LoginWallException : Exception()

    private data class VideoHit(val videoUrl: String, val title: String)

    /** GET the page and parse a direct video URL out of its HTML. Null = try the WebView. */
    private suspend fun fetchVideoUrlByHttp(pageUrl: String, cookies: String): VideoHit? =
        withContext(Dispatchers.IO) {
            val requestBuilder = Request.Builder().url(pageUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml")
            if (cookies.isNotBlank()) requestBuilder.header("Cookie", cookies)
            http.newCall(requestBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                if (isLoginWallUrl(finalUrl)) throw LoginWallException()
                if (!resp.isSuccessful) return@withContext null
                val html = resp.body?.string().orEmpty()
                if (html.isBlank()) return@withContext null
                val videoUrl = extractVideoUrlFromHtml(html) ?: return@withContext null
                VideoHit(videoUrl, extractTitleFromHtml(html).orEmpty())
            }
        }

    /** Download the direct video URL into the queue dir. Returns the file. */
    private suspend fun downloadVideo(
        videoUrl: String,
        pageUrl: String,
        cookies: String,
        item: QueuedUpload,
        pageTitle: String,
    ): File = withContext(Dispatchers.IO) {
        val ext = videoUrl.substringBefore('?').substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("mp4", "mov", "webm", "mkv") } ?: "mp4"
        val title = pageTitle.ifBlank { item.title }.ifBlank { "reel" }
        val base = sanitizeReelFileName(title).ifBlank { "reel" }
        val fileName = "$base.$ext"
        val dir = File(context.filesDir, "upload-queue/${item.id}").apply { mkdirs() }
        val dest = File(dir, fileName)
        val requestBuilder = Request.Builder().url(videoUrl)
            .header("User-Agent", DESKTOP_UA)
            .header("Referer", pageUrl)
        if (cookies.isNotBlank()) requestBuilder.header("Cookie", cookies)
        http.newCall(requestBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ImgVaultException("Reel video download failed: HTTP ${resp.code} from the video host.")
            }
            if (resp.header("Content-Type").orEmpty().contains("text/html")) {
                throw ImgVaultException("The video link returned a page, not a video file — the reel link may have expired. Share it again.")
            }
            val body = resp.body ?: throw ImgVaultException("Reel video download failed: empty response.")
            body.byteStream().use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
        }
        if (!dest.exists() || dest.length() <= 0) {
            dest.delete()
            throw ImgVaultException("Reel video download failed: the downloaded file is empty.")
        }
        Log.d(tag, "reel extraction: downloaded ${dest.length()} bytes -> $fileName")
        dest
    }

    /**
     * WebView extraction: load the page in an attached invisible WebView
     * and read the video src out of the live DOM. Same traps as the
     * TeraBox refresher: the WebView MUST be attached to the window
     * (1x1 INVISIBLE on the decor view) or it never loads, and settings
     * + client go BEFORE loadUrl. Returns null when the page has no
     * video (or the load times out) — the caller fails loudly.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractFromWebView(pageUrl: String): VideoHit? {
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val webView = WebView(context)
                    val activity = context as? Activity
                    val decor = activity?.window?.decorView as? ViewGroup
                    webView.visibility = View.INVISIBLE
                    decor?.addView(webView, ViewGroup.LayoutParams(1, 1))
                    val detach = {
                        runCatching { decor?.removeView(webView) }
                        runCatching { webView.destroy() }
                    }
                    cont.invokeOnCancellation { detach() }
                    CookieManager.getInstance().setAcceptCookie(true)
                    webView.settings.javaScriptEnabled = true
                    webView.settings.domStorageEnabled = true
                    webView.settings.databaseEnabled = true
                    webView.settings.userAgentString = DESKTOP_UA
                    // A raw string: the JS regexes keep their single
                    // backslashes, no Kotlin escaping to get wrong.
                    val findVideoJs = """
                        (function(){var v=document.querySelector('video');
                        var src=v?(v.currentSrc||v.src||''):'';
                        if(!src||src.indexOf('blob:')===0){var h=document.documentElement?document.documentElement.outerHTML:'';
                        var m=h.match(/"browser_native_hd_url"\s*:\s*"([^"]+)"/)||h.match(/"playable_url"\s*:\s*"([^"]+)"/)||h.match(/"video_url"\s*:\s*"([^"]+)"/);
                        if(m)src=m[1];}
                        if(!src){var o=document.querySelector('meta[property="og:video:url"],meta[property="og:video:secure_url"]');if(o)src=o.content||'';}
                        var t=document.querySelector('meta[property="og:title"]');
                        return JSON.stringify({src:src,title:t?t.content||'':''});})()
                    """.trimIndent()
                    var attempts = 0
                    fun readOnce() {
                        attempts++
                        webView.evaluateJavascript(findVideoJs) { raw ->
                            val hit = runCatching {
                                val inner = Json.decodeFromString<String>(raw ?: "\"\"")
                                val obj = Json.parseToJsonElement(inner).jsonObject
                                val src = obj["src"]?.jsonPrimitive?.content.orEmpty()
                                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                                if (src.isBlank() || src.startsWith("blob:")) null
                                else VideoHit(unescapeJsonUrl(src), title)
                            }.getOrNull()
                            if (hit != null) {
                                detach()
                                if (cont.isActive) cont.resume(hit)
                            } else if (attempts < 2) {
                                // The reel player mounts late — one more read.
                                webView.postDelayed({ readOnce() }, 5000)
                            } else {
                                detach()
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    }
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)
                            // The player mounts after load — read a few
                            // seconds later, not at the finish instant.
                            view.postDelayed({ readOnce() }, 4000)
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: android.webkit.WebResourceRequest?,
                            error: android.webkit.WebResourceError?,
                        ) {
                            super.onReceivedError(view, request, error)
                            Log.w(tag, "reel extraction: page error ${error?.description}")
                            detach()
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    webView.loadUrl(pageUrl)
                }
            }
        } ?: run {
            Log.w(tag, "reel extraction: WebView timed out after ${TIMEOUT_MS}ms")
            null
        }
    }

    private fun isLoginWallUrl(url: String): Boolean =
        url.contains("/login", ignoreCase = true) ||
            url.contains("checkpoint", ignoreCase = true)

    private fun siteName(url: String): String = when {
        "facebook.com" in url || "fb.watch" in url -> "Facebook"
        "instagram.com" in url -> "Instagram"
        "youtube.com" in url || "youtu.be" in url -> "YouTube"
        "tiktok.com" in url -> "TikTok"
        else -> "page"
    }
}

/** First http(s) URL in shared text (captions often carry text around the link). */
fun extractFirstUrl(text: String): String? {
    val m = Regex("""https?://\S+""").find(text) ?: return null
    return m.value.trimEnd('.', ',', ')', ']', '"', '\'')
}

/** Direct video URL out of page HTML, best quality first. Null = no video found. */
fun extractVideoUrlFromHtml(html: String): String? {
    // Facebook HD, then the plain playable URL, then og:video, then
    // Instagram's video_url, then any <video src>.
    val patterns = listOf(
        Regex(""""browser_native_hd_url"\s*:\s*"((?:[^"\\]|\\.)*)""""),
        Regex(""""playable_url"\s*:\s*"((?:[^"\\]|\\.)*)""""),
        Regex("""<meta[^>]+property=["']og:video:secure_url["'][^>]+content=["']([^"']+)["']"""),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:secure_url["']"""),
        Regex("""<meta[^>]+property=["']og:video:url["'][^>]+content=["']([^"']+)["']"""),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:video:url["']"""),
        Regex(""""video_url"\s*:\s*"((?:[^"\\]|\\.)*)""""),
        Regex("""<video[^>]+src=["']([^"']+)["']"""),
    )
    for (pattern in patterns) {
        val raw = pattern.find(html)?.groupValues?.getOrNull(1).orEmpty()
        if (raw.isBlank() || raw.startsWith("blob:")) continue
        val url = unescapeJsonUrl(raw)
        if (url.startsWith("http")) return url
    }
    return null
}

/** og:title out of page HTML, for the file name. */
fun extractTitleFromHtml(html: String): String? {
    val patterns = listOf(
        Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']"""),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:title["']"""),
        Regex("""<title>([^<]+)</title>"""),
    )
    for (pattern in patterns) {
        val title = pattern.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (title.isNotBlank()) return title
    }
    return null
}

/** Unescape a JSON string value: \/ \u0026 &amp; and generic \uXXXX. */
fun unescapeJsonUrl(raw: String): String {
    var s = raw.replace("\\/", "/").replace("&amp;", "&")
    s = Regex("""\\u([0-9a-fA-F]{4})""").replace(s) { m ->
        m.groupValues[1].toInt(16).toChar().toString()
    }
    return s
}

/** A page title as a safe file name (no path separators, capped at 120 chars). */
fun sanitizeReelFileName(title: String): String {
    var name = title.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
        .replace(Regex("\\s+"), " ").trim().trimEnd('.', '_', ' ')
    if (name.length > 120) name = name.take(120).trimEnd('.', '_', ' ')
    return name
}
