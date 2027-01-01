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
import com.imgvault.app.core.ForegroundActivity
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.link.RenderedPreviewOutcome
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.net.URLDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.coroutines.resume

/**
 * Link media extraction (1.0.47) — yt-dlp, the way the extension does
 * it. The per-site scrapers are GONE (1.0.41 plain-HTTP video parse +
 * WebView video-DOM read deleted): one generic extractor for every
 * site, and the extension's fixes ported, not re-derived.
 *
 * The core invocation mirrors `native-host/src-tauri/src/main.rs`
 * `download_video`: `yt-dlp <url> --verbose -o <output> -f
 * "bestvideo+bestaudio/best" --merge-output-format mkv
 * --windows-filenames --no-playlist --progress --newline --print
 * after_move:filepath`, plus `--cookies <temp Netscape file>`.
 *
 * Android adaptations, each labelled where it happens:
 * - `--impersonate chrome` is NOT passed: it needs a curl-cffi yt-dlp
 *   build, and no free Android packaging has one (the Pro
 *   ffmpegkit-maintained build sells it). The closest equivalent is
 *   `--user-agent` with a desktop Chrome UA.
 * - merging needs ffmpeg: the `:ffmpeg` artifact is bundled and
 *   initialised; when it cannot start (e.g. a 16 KB page-size device
 *   refusing its 4 KB-aligned libwebp), the download retries with
 *   single-stream `best`, which needs no merge.
 * - the bundled yt-dlp (2025.11.12) is too old for current YouTube
 *   (HTTP 403 on SABR streams) — the library's `updateYoutubeDL`
 *   pulls the latest stable script once per process, best-effort.
 * - the app is arm64-v8a only (see build.gradle.kts) and the library
 *   needs `android:extractNativeLibs="true"` (see the manifest).
 *
 * Order, and every step is labelled in the log — never a silent
 * fallback:
 * 1. yt-dlp, merged bestvideo+bestaudio (mkv). A 403 on the video CDN
 *    (or an ffmpeg failure) retries once with single-stream `best`
 *    (`[RETRY_WITH_BEST_FORMAT]`, background.js ~3649).
 * 2. 2nd-method fallbacks (background.js ~5966-6610): Suno →
 *    suno-resolve (`SunoApi.kt`, parity #9: clip lookup, official
 *    download polling, then the labelled `[suno-encrypted]` 3rd
 *    method — playback-license decrypt to .m4a); TeraBox →
 *    terabox-resolve (direct dlink via the TeraBox API, then a
 *    plain download); browser challenge (403 on the page fetch) →
 *    browser-resolve (direct media URL out of the rendered page,
 *    fed back to yt-dlp).
 * 3. Photo post: no video, but the page has og:image / twitter:image
 *    meta tags → the image file(s), same as 1.0.46.
 */
class LinkMediaExtractor(
    private val context: Context,
    private val http: OkHttpClient,
    private val cookieSync: CookieSync? = null,
) {
    private val tag = "ImgVault"

    /** why the last rendered scrape produced nothing ("" when it loaded) */
    @Volatile
    private var lastScrapeFailure: String = ""

    /**
     * The cookie-sync mailbox reader — the ServiceLocator singleton, so
     * the in-memory cache survives across shares. A test can inject its
     * own; production never passes one.
     */
    private val sync: CookieSync by lazy { cookieSync ?: ServiceLocator.cookieSync }

    companion object {
        private const val TIMEOUT_MS = 30_000L
        private const val YTDLP_TIMEOUT_MS = 180_000L
        private const val YTDLP_UPDATE_TIMEOUT_MS = 60_000L
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        @Volatile
        private var ytdlpReady = false

        @Volatile
        private var ytdlpUpdated = false

        @Volatile
        private var ffmpegReady = false

        private val initMutex = Mutex()
    }

    /**
     * Extract the shared link into downloaded file(s) in the queue dir.
     * Returns the file(s): one video, or up to [MAX_LINK_IMAGES] images
     * from a photo post. Throws [ImgVaultException] with a loud,
     * actionable reason when nothing can be extracted.
     */
    suspend fun extract(item: QueuedUpload): List<File> {
        val pageUrl = extractFirstUrl(item.sourceText)
            ?: throw ImgVaultException(
                "This share has no link in it — share the link itself, " +
                    "not a caption without one.",
            )
        val url = rewriteMirrorUrl(pageUrl)
        val host = hostOf(url)
        Log.d(tag, "link extraction: yt-dlp $url")
        val (collected, syncedAtStart) = cookiesForUrl(url)
        var cookies = collected
        var syncedUsed = syncedAtStart
        if (syncedUsed?.stale == true) {
            Log.w(tag, "link extraction: ${CookieSync.STALE_NOTE}")
        }
        var cookiesFile = writeNetscapeCookiesFile(cookies, context.cacheDir)
        try {
            ensureYtDlpReady()
            // 1. yt-dlp, merged bestvideo+bestaudio (mkv).
            val firstFailure = try {
                return listOf(
                    runYtDlpWithExtractionRetries(url, cookiesFile, item, "bestvideo+bestaudio/best", merge = true),
                )
            } catch (e: YtDlpFailure) {
                e
            }
            val combined1 = firstFailure.combined
            // 1b. 403 on the video CDN (or ffmpeg unavailable for the
            // merge): single-stream best, once, loudly.
            var failure = firstFailure
            if (isRetryWithBestFailure(combined1) || isFfmpegFailure(combined1)) {
                val why = if (isFfmpegFailure(combined1)) "ffmpeg is unavailable for the merge"
                else "HTTP 403 on the video CDN"
                Log.w(tag, "link extraction: [RETRY_WITH_BEST_FORMAT] $why — retrying with single-stream best")
                try {
                    return listOf(runYtDlp(url, cookiesFile, item, "best", merge = false))
                } catch (e: YtDlpFailure) {
                    failure = e
                }
            }
            var combined = failure.combined
            // 1c. Restricted / login-wall failure: the cookies that were
            // used may be stale or the extension may have pushed fresh
            // ones since — re-read the mailbox with forceRefresh and retry
            // the download ONCE with the fresh synced cookies. A retry
            // with the same cookies would just fail the same way, so it
            // only runs when the fresh set differs.
            if (isRestrictedFailure(combined)) {
                val fresh = sync.fetchSyncedCookies(forceRefresh = true)
                val freshForUrl = fresh?.let { syncedCookiesForUrl(it.cookies, url) }.orEmpty()
                if (fresh != null && freshForUrl.isNotEmpty() && freshForUrl != cookies) {
                    Log.w(tag, "link extraction: [cookie-sync-refresh] restricted failure — retrying once with freshly synced cookies")
                    if (fresh.stale) {
                        Log.w(tag, "link extraction: ${CookieSync.STALE_NOTE}")
                    }
                    cookiesFile?.delete()
                    cookies = freshForUrl
                    syncedUsed = fresh
                    cookiesFile = writeNetscapeCookiesFile(cookies, context.cacheDir)
                    try {
                        return listOf(
                            runYtDlpWithExtractionRetries(url, cookiesFile, item, "bestvideo+bestaudio/best", merge = true),
                        )
                    } catch (e: YtDlpFailure) {
                        failure = e
                        combined = failure.combined
                    }
                }
            }
            // 2. 2nd-method fallbacks.
            if (isSunoUrl(url) && isSunoUnsupportedFailure(url, combined)) {
                Log.w(tag, "link extraction: [suno-resolve] yt-dlp has no Suno extractor — resolving via the Suno studio API (2nd method)")
                return listOf(resolveSuno(url, cookies, item))
            }
            if (isTeraBoxUrl(url) && isTeraBoxUnsupportedFailure(url, combined)) {
                Log.w(tag, "link extraction: [terabox-resolve] yt-dlp has no TeraBox extractor — resolving the direct media URL via the TeraBox API")
                val resolved = resolveTeraBoxMediaUrl(url)
                val cookieHeader = cookies.joinToString("; ") { "${it.name}=${it.value}" }
                return listOf(downloadVideo(resolved.mediaUrl, url, cookieHeader, item, resolved.pageTitle))
            }
            if (isBrowserChallengeFailure(combined)) {
                Log.w(tag, "link extraction: [browser-resolve] yt-dlp was blocked by a browser challenge — resolving the direct media URL from the rendered page")
                val resolved = try {
                    browserResolveDirectMediaUrl(url)
                } catch (e: Exception) {
                    throw ImgVaultException(
                        "Download failed: the site blocked yt-dlp with a browser challenge (HTTP 403), " +
                            "and the 2nd method (browser-resolve) could not recover: ${e.message}",
                    )
                }
                Log.w(tag, "link extraction: [browser-resolve] retrying the download with the direct media URL — 2nd method in use")
                try {
                    return listOf(runYtDlp(resolved.mediaUrl, cookiesFile, item, "bestvideo+bestaudio/best", merge = true))
                } catch (e: YtDlpFailure) {
                    throw ImgVaultException(
                        "Download failed: the site blocked yt-dlp with a browser challenge (HTTP 403), " +
                            "and the 2nd method (browser-resolve) could not recover: ${e.message?.take(200)}",
                    )
                }
            }
            // The stale note rides on every failure message the user can
            // see from here on — the summary, the login-wall throw and the
            // no-media throw — never only in the log.
            val staleSuffix =
                if (syncedUsed?.stale == true) " ${CookieSync.STALE_NOTE}" else ""
            // 2b. Video-expectation gate (user bug, 1.0.81): a reel /
            // watch URL is a VIDEO. When yt-dlp fails on it (Instagram
            // login wall, stale synced cookies), the photo-post image
            // fallback below used to download the og:image poster and
            // insert it as an image — "Instagram.webp" in the queue
            // where a reel should be. That silent degradation is
            // banned: try the rendered page for a direct video URL
            // (labelled 2nd method), else fail loudly naming the
            // reason. The poster is never saved instead.
            if (urlExpectsVideo(url)) {
                val renderedVideo = try {
                    val scraped = scrapeRenderedPage(url, cookies)
                    scraped?.let { pickDirectMediaCandidate(it) }
                        ?.takeIf { isDirectVideoUrl(it) }
                } catch (e: Exception) {
                    Log.w(tag, "link extraction: [rendered-video-resolve] scrape failed: ${e.message}")
                    null
                }
                if (renderedVideo != null) {
                    Log.w(tag, "link extraction: [rendered-video-resolve] yt-dlp failed on a video link — downloading the direct video URL from the rendered page (2nd method)")
                    try {
                        return listOf(runYtDlp(renderedVideo, cookiesFile, item, "bestvideo+bestaudio/best", merge = true))
                    } catch (e: YtDlpFailure) {
                        throw ImgVaultException(
                            videoLinkFailureMessage(host, combined, staleSuffix) +
                                " The 2nd method (rendered-video-resolve) also failed: ${e.message?.take(200)}",
                        )
                    }
                }
                throw ImgVaultException(videoLinkFailureMessage(host, combined, staleSuffix))
            }
            // 3. Photo post: no video, but the page has images.
            val cookieHeader = cookies.joinToString("; ") { "${it.name}=${it.value}" }
            // The plain fetch first — cheap, and it works for public
            // pages. A failure here is not the end: the rendered page,
            // logged in with the same cookies, may still expose the
            // image, so the failure is remembered, not thrown yet.
            var imageFallbackFailure: ImgVaultException? = null
            val images = try {
                imageFallback(url, cookieHeader, item)
            } catch (e: ImgVaultException) {
                imageFallbackFailure = e
                emptyList()
            }
            if (images.isNotEmpty()) {
                Log.d(tag, "link extraction: ${images.size} image URL(s) found ($host)")
                return images
            }
            // 3b. Rendered-page image resolve (1.0.58): the fully
            // automated path for JS/login-gated photo posts
            // (facebook.com/share/p/…) — the page in the invisible
            // WebView, seeded with the caller's cookies, and the post
            // image out of the rendered DOM. No manual step: sharing
            // the link extracts the image directly.
            val rendered = try {
                renderedImageResolve(url, cookies, item)
            } catch (e: ImgVaultException) {
                throw if (staleSuffix.isNotEmpty()) ImgVaultException(e.message.orEmpty() + staleSuffix, e) else e
            }
            if (rendered.files.isNotEmpty()) {
                Log.d(tag, "link extraction: ${rendered.files.size} image URL(s) from the rendered page ($host)")
                return rendered.files
            }
            // Every method ran and none found media: name each one
            // and why it failed. The old message blamed yt-dlp alone
            // ("no extractor for this site") even when the plain
            // fetch and the rendered scrape were the methods that
            // actually mattered for a photo post — and in the worker
            // re-download path the scrape could not even attach its
            // WebView (user bug, 2027-01-01).
            throw ImgVaultException(
                extractionFailureMessage(
                    host = host,
                    ytDlpReason = summarizeYtDlpFailure(combined)
                        ?: "no video/media extractor matched this page",
                    plainReason = imageFallbackFailure?.message
                        ?: "no meta image on the fetched page",
                    renderedReason = rendered.failureReason
                        .ifBlank { "rendered page exposed no usable image" },
                ) + staleSuffix,
            )
        } finally {
            cookiesFile?.delete()
        }
    }

    /**
     * Start the yt-dlp engine once per process: extract Python + the
     * yt-dlp script from the APK, start ffmpeg, then pull the latest
     * stable yt-dlp script (the bundled one is too old for current
     * YouTube). The update is best-effort — a failed update logs loudly
     * and the bundled script is used instead of failing the share.
     */
    private suspend fun ensureYtDlpReady() {
        if (ytdlpReady) return
        initMutex.withLock {
            if (ytdlpReady) return
            val appContext = context.applicationContext
            withContext(Dispatchers.IO) {
                try {
                    YoutubeDL.getInstance().init(appContext)
                } catch (e: Exception) {
                    throw ImgVaultException(
                        "yt-dlp could not start on this phone: ${e.message ?: e::class.java.simpleName}",
                    )
                }
                try {
                    FFmpeg.getInstance().init(appContext)
                    ffmpegReady = true
                } catch (e: Exception) {
                    Log.w(tag, "yt-dlp: ffmpeg could not start (${e.message}) — merges will fall back to single-stream best")
                    ffmpegReady = false
                }
                if (!ytdlpUpdated) {
                    ytdlpUpdated = true
                    val status = withTimeoutOrNull(YTDLP_UPDATE_TIMEOUT_MS) {
                        runCatching {
                            YoutubeDL.getInstance().updateYoutubeDL(appContext, YoutubeDL.UpdateChannel.STABLE)
                        }.getOrNull()
                    }
                    Log.d(tag, "yt-dlp: self-update: ${status ?: "failed/timed out — continuing with the bundled yt-dlp"}")
                }
            }
            ytdlpReady = true
        }
    }

    /**
     * One yt-dlp run with the extension's retry rule (`main.rs`
     * `should_retry_extraction`): a page the site served unreadable
     * ("unable to extract universal data for rehydration") or a 403
     * retries up to 2 more times.
     */
    private suspend fun runYtDlpWithExtractionRetries(
        url: String,
        cookiesFile: File?,
        item: QueuedUpload,
        format: String,
        merge: Boolean,
    ): File {
        var last: YtDlpFailure? = null
        for (attempt in 0..2) {
            try {
                return runYtDlp(url, cookiesFile, item, format, merge, attempt)
            } catch (e: YtDlpFailure) {
                last = e
                if (!shouldRetryExtraction(attempt, e.combined)) throw e
                Log.w(tag, "yt-dlp: extraction failed, retry ${attempt + 2}/3: ${e.message?.take(120)}")
            }
        }
        throw last!!
    }

    /** One yt-dlp download into the queue dir. Throws [YtDlpFailure] on any failure. */
    private suspend fun runYtDlp(
        url: String,
        cookiesFile: File?,
        item: QueuedUpload,
        format: String,
        merge: Boolean,
        attempt: Int = 0,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "upload-queue/${item.id}").apply { mkdirs() }
        val template = File(dir, "%(title).120B [%(id)s].%(ext)s").absolutePath
        val request = YoutubeDLRequest(url)
            .addOption("--verbose")
            .addOption("-o", template)
            .addOption("-f", format)
        if (merge) request.addOption("--merge-output-format", "mkv")
        request.addOption("--windows-filenames")
            .addOption("--no-playlist")
            .addOption("--progress")
            .addOption("--newline")
            .addOption("--print", "after_move:filepath")
            .addOption("--user-agent", DESKTOP_UA)
        if (cookiesFile != null) request.addOption("--cookies", cookiesFile.absolutePath)
        val processId = "extract-${item.id}-$attempt"
        val response = try {
            val deferred = async {
                runCatching {
                    YoutubeDL.execute(request, processId = processId) { progress, eta, _ ->
                        Log.d(tag, "yt-dlp: ${progress.toInt()}% (ETA ${eta}s)")
                    }
                }
            }
            val result = withTimeoutOrNull(YTDLP_TIMEOUT_MS) { deferred.await() }
                ?: run {
                    YoutubeDL.destroyProcessById(processId)
                    deferred.cancel()
                    throw YtDlpFailure("yt-dlp timed out after ${YTDLP_TIMEOUT_MS / 1000}s on $url")
                }
            result.getOrElse { e ->
                when (e) {
                    is YoutubeDLException -> throw YtDlpFailure(e.message.orEmpty().ifBlank { "yt-dlp failed with no message" })
                    is YoutubeDL.CanceledException -> throw YtDlpFailure("yt-dlp was cancelled")
                    else -> throw e
                }
            }
        } catch (e: YtDlpFailure) {
            throw e
        }
        findDownloadedFile(dir, response.out, response.err)
            ?: throw YtDlpFailure(
                "yt-dlp finished but no file appeared in ${dir.absolutePath}. " +
                    "stdout tail: ${response.out.takeLast(500)}",
            )
    }

    /**
     * The downloaded file: the `--print after_move:filepath` line from
     * stdout first (last absolute path that exists), then the queue dir
     * listing as the fallback (the dir starts empty for a link row).
     */
    private fun findDownloadedFile(dir: File, stdout: String, stderr: String): File? {
        val lines = (stdout.lines() + stderr.lines()).asReversed()
        for (line in lines) {
            val path = line.trim()
            if (path.startsWith("/") && File(path).exists() && File(path).isFile) return File(path)
        }
        return dir.listFiles()
            ?.filter { it.isFile && isMediaFileName(it.name) }
            ?.maxByOrNull { it.length() }
    }

    private fun isMediaFileName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("mp4", "mkv", "webm", "mov", "m4v", "avi", "ts", "mp3", "m4a", "opus", "flac", "wav", "jpg", "jpeg", "png", "gif", "webp")
    }

    /**
     * The app's WebView cookies for the target host + parent domains
     * (background.js `getCookiesForYtDlp` / `cookieDomainsForUrl`):
     * the user's real logged-in sessions, so restricted posts work.
     * The jar only hands back name=value pairs — domain, path, expiry
     * and secure are not recoverable, so each row is written for the
     * exact host it was read for (host_only) with a session expiry,
     * exactly like the extension writes a session cookie (expiry 0).
     */
    private suspend fun collectCookies(pageUrl: String): List<BrowserCookie> = withContext(Dispatchers.Main) {
        val domains = cookieDomainsForUrl(pageUrl)
        val seen = linkedMapOf<String, BrowserCookie>()
        for (domain in domains) {
            val host = domain.trimStart('.')
            val header = runCatching { CookieManager.getInstance().getCookie("https://$host") }.getOrNull().orEmpty()
            for (pair in header.split(';')) {
                val name = pair.substringBefore('=').trim()
                if (name.isEmpty() || name in seen) continue
                val value = pair.substringAfter('=', "").trim()
                seen[name] = BrowserCookie(
                    domain = host,
                    hostOnly = true,
                    path = "/",
                    secure = true,
                    expirationDate = 0,
                    name = name,
                    value = value,
                )
            }
        }
        seen.values.toList()
    }

    /**
     * TeraBox 2nd method (background.js `resolveTeraBoxMediaUrl`, step
     * 1): the link's path / fs_id resolves to a currently-valid DLNA
     * dlink through the TeraBox API the app already has. Step 2 (an
     * open browser tab) has no Android equivalent — a TeraBox page
     * with no path or id falls through to browser-resolve instead.
     */
    private suspend fun resolveTeraBoxMediaUrl(pageUrl: String): ResolvedMedia {
        if (ServiceLocator.settings.teraboxCookie.isNullOrBlank()) {
            throw ImgVaultException("No TeraBox session cookie found. Log in to TeraBox or set the cookie in Settings.")
        }
        val target = parseTeraBoxTarget(pageUrl)
            ?: throw ImgVaultException(
                "Could not resolve a direct media URL from TeraBox: the link carries no file path or id. " +
                    "Ensure the video file exists in your TeraBox account.",
            )
        val client = ServiceLocator.teraBoxClient
        val dlink = when {
            target.path.isNotEmpty() -> client.fileLinks(target.path).first.takeIf { it.isNotEmpty() }
            target.fsId.isNotEmpty() -> client.resolveDlink(target.fsId, target.fileName)
            target.fileName.isNotEmpty() -> client.resolveDlink("", target.fileName)
            else -> null
        }
        val mediaUrl = dlink?.takeIf { it.isNotEmpty() }
            ?: throw ImgVaultException(
                "TeraBox /api/filemetas returned no dlink for ${target.path.ifEmpty { target.fsId }}. " +
                    "Ensure the video file exists in your TeraBox account.",
            )
        val name = target.fileName.ifBlank { target.path.substringAfterLast('/').ifBlank { "terabox-video.mp4" } }
        return ResolvedMedia(mediaUrl, name, name.substringBeforeLast('.'))
    }

    /**
     * Browser 2nd method (background.js `browserResolveDirectMediaUrl`):
     * the direct media URL out of the rendered page, fed back to yt-dlp
     * by the caller. Top frame only, up to 4 scrape attempts — the
     * player mounts late, and a stuck frame enumeration must never hang
     * the download.
     */
    private suspend fun browserResolveDirectMediaUrl(pageUrl: String): ResolvedMedia {
        val scraped = scrapeRenderedPage(pageUrl)
        val picked = scraped?.let { pickDirectMediaCandidate(it) }
        if (picked == null) {
            val seen = (scraped?.mediaUrls.orEmpty().size + scraped?.htmlUrls.orEmpty().size)
            val scrapeError = scraped?.scrapeError?.takeIf { it.isNotEmpty() }?.let { " Scrape error: $it." }.orEmpty()
            throw ImgVaultException(
                "the rendered page exposed no direct media URL ($seen candidate links seen). " +
                    "Open the video page, start playback, then retry.$scrapeError",
            )
        }
        Log.d(tag, "link extraction: [browser-resolve] resolved direct media URL: ${describeUrl(picked)}")
        return ResolvedMedia(picked, mediaBaseName(picked), scraped?.title.orEmpty())
    }

    /**
     * Rendered-page image resolve (1.0.58): the post image out of the
     * rendered page, logged in with the caller's cookies. This is what
     * the plain fetch cannot do — Facebook serves a login/JS shell to
     * a plain fetch, so the meta image never appears there, but the
     * rendered page has it. Null = the render exposed no usable image
     * (the caller falls through to the no-media error); a download
     * failure throws loudly, same as the plain image fallback.
     */
    private suspend fun renderedImageResolve(
        pageUrl: String,
        cookies: List<BrowserCookie>,
        item: QueuedUpload,
    ): RenderedResolveOutcome {
        val scraped = try {
            scrapeRenderedPage(pageUrl, cookies, wantImages = true)
        } catch (e: Exception) {
            Log.w(tag, "link extraction: [rendered-image-resolve] scrape failed: ${e.message}")
            return RenderedResolveOutcome(
                emptyList(),
                "scrape failed: ${e.message ?: e::class.java.simpleName}",
            )
        } ?: run {
            Log.w(tag, "link extraction: [rendered-image-resolve] rendered page did not load")
            return RenderedResolveOutcome(
                emptyList(),
                lastScrapeFailure.ifBlank { "rendered page did not load" },
            )
        }
        val candidates = pickRenderedImageCandidates(scraped)
        if (candidates.isEmpty()) {
            // Ambiguous large images on a social post page fail
            // loudly here instead of falling through to a generic
            // no-media error — and never upload a guessed image.
            renderedImageAmbiguity(scraped)?.let { throw ImgVaultException(it) }
            Log.d(tag, "link extraction: [rendered-image-resolve] rendered page exposed no usable image")
            return RenderedResolveOutcome(
                emptyList(),
                scraped.scrapeError.ifBlank { "rendered page exposed no usable image" },
            )
        }
        Log.d(tag, "link extraction: [rendered-image-resolve] ${candidates.size} image URL(s) from the rendered page")
        val cookieHeader = cookies.joinToString("; ") { "${it.name}=${it.value}" }
        return RenderedResolveOutcome(
            downloadImages(candidates, pageUrl, cookieHeader, item, scraped.title),
            "",
        )
    }

    /**
     * Suno-resolve (parity #9): the labelled 2nd method after
     * yt-dlp's Suno refusal. The session token comes from the
     * collected cookies when one exists (WebView jar or synced
     * desktop session); the encrypted tier works anonymously
     * through Suno's guest license. The downloaded file lands in
     * the queue dir under the resolver's name; provenance stays
     * the original Suno page URL on the queue row.
     */
    private suspend fun resolveSuno(
        url: String,
        cookies: List<BrowserCookie>,
        item: QueuedUpload,
    ): File {
        val token = pickSunoSessionToken(cookies)
        val api = SunoApi(http)
        val target = try {
            api.resolve(url, token) { step ->
                Log.w(tag, "link extraction: $step")
            }
        } catch (e: ImgVaultException) {
            throw ImgVaultException(
                "Download failed: yt-dlp has no native extractor for Suno, " +
                    "and the 2nd method (suno-resolve) could not recover: ${e.message}",
                e,
            )
        }
        val dir = File(context.filesDir, "upload-queue/${item.id}").apply { mkdirs() }
        val dest = File(dir, target.fileName)
        return try {
            when (target) {
                is SunoResolveTarget.Direct -> api.downloadDirect(target, dest) { step ->
                    Log.w(tag, "link extraction: $step")
                }
                is SunoResolveTarget.Encrypted -> {
                    Log.w(tag, "link extraction: [suno-encrypted] encrypted stream — decrypting locally (3rd method)")
                    api.downloadEncrypted(target, dest, token) { step ->
                        Log.w(tag, "link extraction: $step")
                    }
                }
            }
        } catch (e: ImgVaultException) {
            throw ImgVaultException(
                "Download failed: the Suno ${target.sourceKind} tier failed: ${e.message}",
                e,
            )
        }
    }

    /**
     * Cookies for a page: the WebView jar first, the extension's
     * synced desktop session when the jar has none for the domain
     * (1.0.49). A corrupt sync blob throws loudly (a wrong key must
     * never read as "no sync"); no key / no row / no Neon just
     * returns the jar cookies, as before.
     */
    private suspend fun cookiesForUrl(
        url: String,
    ): Pair<List<BrowserCookie>, SyncedCookies?> {
        val cookies = collectCookies(url)
        if (cookies.isNotEmpty()) return cookies to null
        val synced = sync.fetchSyncedCookies()
        val forUrl = synced?.let { syncedCookiesForUrl(it.cookies, url) }.orEmpty()
        if (forUrl.isEmpty()) return cookies to null
        Log.d(
            tag,
            "link extraction: no WebView cookies for ${hostOf(url)} — " +
                "using ${forUrl.size} synced cookie(s) from the extension",
        )
        return forUrl to synced
    }

    /**
     * The link-preview second method (1.0.65): a preview image URL
     * out of the RENDERED page, for the gallery tile heal. Same
     * machinery as [renderedImageResolve] — invisible WebView seeded
     * with the caller's cookies, meta images first, else the largest
     * content <img> — but it returns the URL instead of downloading
     * the file, and it names its failure class instead of collapsing
     * to null: page never loaded vs scrape error vs rendered with no
     * usable image are three different tile reasons.
     */
    suspend fun scrapeRenderedPreview(pageUrl: String): RenderedPreviewOutcome {
        val (cookies, _) = cookiesForUrl(pageUrl)
        val scraped = scrapeRenderedPage(pageUrl, cookies, wantImages = true)
            ?: return RenderedPreviewOutcome.Failed(
                "rendered page did not load (timeout or load error)",
            )
        val candidates = pickRenderedImageCandidates(scraped)
        if (candidates.isNotEmpty()) {
            Log.d(
                tag,
                "link preview: [rendered-page] ${candidates.size} " +
                    "image URL(s) from the rendered page",
            )
            return RenderedPreviewOutcome.Found(candidates.first())
        }
        if (scraped.scrapeError.isNotEmpty()) {
            return RenderedPreviewOutcome.Failed(
                "rendered scrape error: ${scraped.scrapeError}",
            )
        }
        return RenderedPreviewOutcome.NoImage
    }

    /**
     * Creation-time scrape for "Save as link" (parity #4): the page
     * title + og preview for a NEW link row. Plain fetch first
     * (seeded cookies, og chain); no image there → the labelled
     * [rendered-page] second method, same as the tile heal. A page
     * that yields nothing returns empty fields with the method
     * named — the save still proceeds (extension parity: a failed
     * preview scrape never blocks saving the link, the heal fixes
     * it later), but the failure is logged, never silent.
     */
    suspend fun scrapeLinkSavePreview(pageUrl: String): LinkSavePreview {
        val (cookies, _) = cookiesForUrl(pageUrl)
        val cookieHeader = cookies.joinToString("; ") { "${it.name}=${it.value}" }
        val html = runCatching { fetchPageHtml(pageUrl, cookieHeader) }
            .onFailure {
                Log.w(tag, "link save: [plain-fetch] page fetch failed: ${it.message}")
            }
            .getOrNull()
        var title = ""
        var preview = ""
        if (html != null) {
            title = extractTitleFromHtml(html).orEmpty()
            preview = extractImageUrlsFromHtml(html, pageUrl).firstOrNull().orEmpty()
            if (preview.isNotEmpty()) {
                Log.d(tag, "link save: [plain-fetch] preview found for ${hostOf(pageUrl)}")
                return LinkSavePreview(title = title, previewImageUrl = preview, method = "plain-fetch")
            }
            Log.d(tag, "link save: [plain-fetch] no preview image — trying [rendered-page]")
        }
        return when (val rendered = scrapeRenderedPreview(pageUrl)) {
            is RenderedPreviewOutcome.Found ->
                LinkSavePreview(title = title, previewImageUrl = rendered.url, method = "rendered-page")
            is RenderedPreviewOutcome.NoImage -> {
                Log.w(tag, "link save: no preview image on the page, rendered either — saving without one")
                LinkSavePreview(title = title, previewImageUrl = "", method = "none")
            }
            is RenderedPreviewOutcome.Failed -> {
                Log.w(tag, "link save: [rendered-page] ${rendered.reason} — saving without a preview")
                LinkSavePreview(title = title, previewImageUrl = "", method = "none")
            }
        }
    }

    /**
     * Scrape direct media URLs from the rendered page in an attached
     * invisible WebView. Same traps as TeraBoxSessionRefresher: the
     * WebView MUST be attached to the window (1x1 INVISIBLE on the
     * decor view) or it never loads, and settings + client go BEFORE
     * loadUrl. Returns the last scrape (possibly empty) or null on a
     * load error / timeout — the caller picks or throws.
     *
     * `cookies` are seeded into the jar before the load so the page
     * opens logged-in (the synced desktop session when the phone's
     * WebView has none) — a logged-out Facebook serves a login shell
     * with no media at all. `wantImages` also collects the page's meta
     * images and every <img> with its rendered size, for the
     * rendered-image resolve; the video gate is unchanged, so
     * browser-resolve reads exactly as before.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun scrapeRenderedPage(
        pageUrl: String,
        cookies: List<BrowserCookie> = emptyList(),
        wantImages: Boolean = false,
    ): ScrapedMedia? {
        lastScrapeFailure = ""
        return withTimeoutOrNull(TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    // The WebView MUST attach to a window or it never
                    // loads. A fresh share passes the Activity; the
                    // UploadWorker re-download only has the
                    // application context, so fall back to the
                    // resumed Activity (the user is looking at the
                    // queue when they tap Retry). No Activity at all
                    // (app closed) = name it, never a silent null
                    // that reads as "no media on the page".
                    val activity = (context as? Activity) ?: ForegroundActivity.current()
                    val decor = activity?.window?.decorView as? ViewGroup
                    if (decor == null) {
                        lastScrapeFailure =
                            "rendered page could not open — the app is not in the foreground; " +
                                "open ImgVault and tap Retry"
                        Log.w(tag, "link extraction: [rendered-page] $lastScrapeFailure")
                        cont.resume(null)
                        return@suspendCancellableCoroutine
                    }
                    val webView = WebView(activity)
                    webView.visibility = View.INVISIBLE
                    decor?.addView(webView, ViewGroup.LayoutParams(1, 1))
                    var detached = false
                    val detach = {
                        if (!detached) {
                            detached = true
                            runCatching { decor?.removeView(webView) }
                            runCatching { webView.destroy() }
                        }
                    }
                    cont.invokeOnCancellation { detach() }
                    CookieManager.getInstance().setAcceptCookie(true)
                    // Seed the caller's cookies before the load: setCookie
                    // is ASYNC, so fire-and-forget the seeds, flush, then
                    // load — the same shape as TeraBoxSessionRefresher
                    // (its callback is unreliable and trips StrictMode
                    // disk reads). No cookies = the WebView's own jar,
                    // exactly as browser-resolve has always run.
                    for (cookie in cookies) {
                        if (cookie.name.isBlank()) continue
                        runCatching {
                            CookieManager.getInstance().setCookie(pageUrl, webViewCookieString(cookie))
                        }
                    }
                    if (cookies.isNotEmpty()) CookieManager.getInstance().flush()
                    webView.settings.javaScriptEnabled = true
                    webView.settings.domStorageEnabled = true
                    webView.settings.databaseEnabled = true
                    webView.settings.userAgentString = DESKTOP_UA
                    // A raw string: the JS regexes keep their single
                    // backslashes, no Kotlin escaping to get wrong.
                    val scrapeJs = """
                        (function(){try{
                        var mediaUrls=[];var push=function(v){if(typeof v==='string'&&v)mediaUrls.push(v);};
                        document.querySelectorAll('video, audio').forEach(function(el){if(el.currentSrc)push(el.currentSrc);if(el.src)push(el.src);el.querySelectorAll('source').forEach(function(s){push(s.src);});});
                        var metaImages=[];['meta[property="og:image:secure_url"]','meta[property="og:image:url"]','meta[property="og:image"]','meta[name="twitter:image:src"]','meta[name="twitter:image"]'].forEach(function(sel){document.querySelectorAll(sel).forEach(function(m){var c=m.getAttribute('content');if(c)metaImages.push(c);});});
                        var contentImages=[];document.querySelectorAll('img').forEach(function(im){var s=im.currentSrc||im.src;var bw=im.naturalWidth||im.width||0;var ss=im.getAttribute('srcset')||'';ss.split(',').forEach(function(part){var bits=part.trim().split(/\s+/);if(bits.length>=2){var m=/^(\d+)w$/.exec(bits[bits.length-1]);if(m&&parseInt(m[1],10)>bw){bw=parseInt(m[1],10);s=bits[0];}}});if(!s)return;var a=im.closest?im.closest('a'):null;var r=im.getBoundingClientRect?im.getBoundingClientRect():null;contentImages.push({src:s,w:bw,h:im.naturalHeight||im.height||0,href:a?a.href:'',top:r?Math.round(r.top+(window.scrollY||0)):-1});});
                        var html=(document.documentElement?document.documentElement.outerHTML:'').replace(/&amp;/g,'&');
                        var htmlUrls=(html.match(/https?:\/\/[^"'\s<>()]+/g)||[]).filter(function(c){return /\.(mp4|m3u8|webm|mkv)(\?|#|$)/i.test(c);});
                        return JSON.stringify({href:location.href,title:document.title||'',mediaUrls:mediaUrls.slice(0,200),htmlUrls:htmlUrls.slice(0,400),metaImages:metaImages.slice(0,20),contentImages:contentImages.slice(0,200)});
                        }catch(e){return JSON.stringify({href:'',title:'',mediaUrls:[],htmlUrls:[],metaImages:[],contentImages:[],scrapeError:String(e)});}})()
                    """.trimIndent()
                    var attempts = 0
                    fun readOnce() {
                        if (detached) return
                        attempts++
                        webView.evaluateJavascript(scrapeJs) { raw ->
                            val scrape = runCatching {
                                val inner = Json.decodeFromString<String>(raw ?: "\"\"")
                                val obj = Json.parseToJsonElement(inner).jsonObject
                                ScrapedMedia(
                                    title = obj["title"]?.jsonPrimitive?.content.orEmpty(),
                                    mediaUrls = obj["mediaUrls"]?.jsonArray
                                        ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty(),
                                    htmlUrls = obj["htmlUrls"]?.jsonArray
                                        ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty(),
                                    scrapeError = obj["scrapeError"]?.jsonPrimitive?.content.orEmpty(),
                                    metaImages = obj["metaImages"]?.jsonArray
                                        ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty(),
                                    contentImages = obj["contentImages"]?.jsonArray
                                        ?.mapNotNull { el ->
                                            runCatching {
                                                val o = el.jsonObject
                                                RenderedImage(
                                                    src = o["src"]?.jsonPrimitive?.content.orEmpty(),
                                                    width = o["w"]?.jsonPrimitive?.intOrNull ?: 0,
                                                    height = o["h"]?.jsonPrimitive?.intOrNull ?: 0,
                                                    anchorHref = o["href"]?.jsonPrimitive?.content.orEmpty(),
                                                    topPx = o["top"]?.jsonPrimitive?.intOrNull ?: -1,
                                                ).takeIf { it.src.isNotBlank() }
                                            }.getOrNull()
                                        }.orEmpty(),
                                    pageUrl = obj["href"]?.jsonPrimitive?.content.orEmpty(),
                                )
                            }.getOrNull()
                            // 1.0.98: on Facebook/Instagram a content-only
                            // first read is not proof — the post image may
                            // not have loaded yet while a suggested post's
                            // image has, and the meta image (the anchor)
                            // may still appear. One more read before a
                            // content-only scrape is accepted there.
                            val socialContentOnly = wantImages && scrape != null &&
                                scrape.metaImages.isEmpty() &&
                                isSocialPostHost(hostOf(scrape.pageUrl.ifBlank { pageUrl })) &&
                                attempts < 2
                            val hasUrls = scrape != null && !socialContentOnly &&
                                (scrape.mediaUrls.isNotEmpty() || scrape.htmlUrls.isNotEmpty() ||
                                    (wantImages && (scrape.metaImages.isNotEmpty() ||
                                        scrape.contentImages.any { it.width >= MIN_RENDERED_IMAGE_SIDE && it.height >= MIN_RENDERED_IMAGE_SIDE })))
                            if (hasUrls) {
                                detach()
                                if (cont.isActive) cont.resume(scrape)
                            } else if (attempts < 4) {
                                // The player mounts late — read again.
                                webView.postDelayed({ readOnce() }, 5000)
                            } else {
                                detach()
                                if (cont.isActive) cont.resume(scrape)
                            }
                        }
                    }
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            super.onPageFinished(view, url)
                            // The player mounts after load — read a few
                            // seconds later, not at the finish instant.
                            // A redirect can finish the page twice; the
                            // detached guard keeps the second read out.
                            view.postDelayed({ readOnce() }, 4000)
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: android.webkit.WebResourceRequest?,
                            error: android.webkit.WebResourceError?,
                        ) {
                            super.onReceivedError(view, request, error)
                            lastScrapeFailure =
                                "rendered page load error: ${error?.description ?: "unknown"}"
                            Log.w(tag, "link extraction: rendered-page error ${error?.description}")
                            detach()
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    webView.loadUrl(pageUrl)
                }
            }
        } ?: run {
            if (lastScrapeFailure.isBlank()) {
                lastScrapeFailure =
                    "rendered page scrape timed out after ${TIMEOUT_MS / 1000}s"
            }
            Log.w(tag, "link extraction: rendered-page scrape timed out after ${TIMEOUT_MS}ms")
            null
        }
    }

    /** GET the page HTML for the image fallback. Null = no page to parse; a login wall throws. */
    private suspend fun fetchPageHtml(pageUrl: String, cookieHeader: String): String? =
        withContext(Dispatchers.IO) {
            val requestBuilder = Request.Builder().url(pageUrl)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "text/html,application/xhtml+xml")
            if (cookieHeader.isNotBlank()) requestBuilder.header("Cookie", cookieHeader)
            http.newCall(requestBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                if (isLoginWallUrl(finalUrl)) throw LoginWallException()
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string().orEmpty().ifBlank { null }
            }
        }

    /** The image fallback: the page's meta images, downloaded. Empty = no images. */
    private suspend fun imageFallback(pageUrl: String, cookieHeader: String, item: QueuedUpload): List<File> {
        val html = try {
            fetchPageHtml(pageUrl, cookieHeader)
        } catch (e: LoginWallException) {
            val loginHint = if (hostOf(pageUrl).contains("facebook", ignoreCase = true)) {
                "log in to Facebook in Settings, then share the post again"
            } else {
                "log in to the site first, then share the post again"
            }
            throw ImgVaultException(
                "This ${hostOf(pageUrl)} post needs a login to see the media — $loginHint.",
            )
        } ?: return emptyList()
        val imageUrls = extractImageUrlsFromHtml(html, pageUrl)
        if (imageUrls.isEmpty()) return emptyList()
        return downloadImages(imageUrls, pageUrl, cookieHeader, item, extractTitleFromHtml(html).orEmpty())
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
        val title = pageTitle.ifBlank { item.title }.ifBlank { "video" }
        val base = sanitizeMediaFileName(title).stripExtension(ext).ifBlank { "video" }
        val fileName = "$base.$ext"
        val dir = File(context.filesDir, "upload-queue/${item.id}").apply { mkdirs() }
        val dest = File(dir, fileName)
        val requestBuilder = Request.Builder().url(videoUrl)
            .header("User-Agent", DESKTOP_UA)
            .header("Referer", pageUrl)
        if (cookies.isNotBlank()) requestBuilder.header("Cookie", cookies)
        http.newCall(requestBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ImgVaultException("Video download failed: HTTP ${resp.code} from the video host.")
            }
            if (resp.header("Content-Type").orEmpty().contains("text/html")) {
                throw ImgVaultException("The video link returned a page, not a video file — the link may have expired. Share it again.")
            }
            val body = resp.body ?: throw ImgVaultException("Video download failed: empty response.")
            // .part + rename: a killed download must never leave a
            // half-written file sitting in the queue dir as if it
            // were the payload.
            val part = File(dir, "$fileName.part")
            body.byteStream().use { input ->
                FileOutputStream(part).use { output -> input.copyTo(output) }
            }
            if (!part.renameTo(dest)) {
                part.delete()
                throw ImgVaultException("Video download failed: could not save the downloaded file.")
            }
        }
        if (!dest.exists() || dest.length() <= 0) {
            dest.delete()
            throw ImgVaultException("Video download failed: the downloaded file is empty.")
        }
        Log.d(tag, "link extraction: downloaded ${dest.length()} bytes -> $fileName")
        dest
    }

    /**
     * Download each image URL into the queue dir. Returns the files, in
     * page order. One bad image must not lose the others — a post whose
     * only image fails still fails loudly below.
     */
    private suspend fun downloadImages(
        imageUrls: List<String>,
        pageUrl: String,
        cookies: String,
        item: QueuedUpload,
        pageTitle: String,
    ): List<File> {
        val files = mutableListOf<File>()
        for ((index, imageUrl) in imageUrls.withIndex()) {
            try {
                // 1.0.82: meta images off IG/FB are square-cropped
                // thumbnails (366x366 webp for a full post photo).
                // The CDN size/crop tokens come off first
                // ([full-size-variant], labelled); a signed URL that
                // refuses the rewrite falls back to the original,
                // named in the log — never a silent thumb when the
                // full image is reachable.
                val fullSize = fullSizeCdnImageUrl(imageUrl)
                files += if (fullSize != imageUrl) {
                    try {
                        Log.d(tag, "link extraction: [full-size-variant] trying the uncropped CDN variant of image ${index + 1}")
                        downloadImage(fullSize, pageUrl, cookies, item, pageTitle, index)
                    } catch (e: Exception) {
                        Log.w(tag, "link extraction: [full-size-variant] refused (${e.message}) — downloading the original URL as served")
                        downloadImage(imageUrl, pageUrl, cookies, item, pageTitle, index)
                    }
                } else {
                    downloadImage(imageUrl, pageUrl, cookies, item, pageTitle, index)
                }
            } catch (e: Exception) {
                Log.w(tag, "link extraction: image ${index + 1} of ${imageUrls.size} failed: ${e.message}")
            }
        }
        if (files.isEmpty()) {
            throw ImgVaultException(
                "The image(s) on this page could not be downloaded — share the image file itself instead.",
            )
        }
        return files
    }

    /** Download one image URL into the queue dir. Returns the file. */
    private suspend fun downloadImage(
        imageUrl: String,
        pageUrl: String,
        cookies: String,
        item: QueuedUpload,
        pageTitle: String,
        index: Int,
    ): File = withContext(Dispatchers.IO) {
        val ext = imageUrl.substringBefore('?').substringAfterLast('.', "").lowercase()
            .takeIf { it in setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp") } ?: "jpg"
        val title = pageTitle.ifBlank { item.title }.ifBlank { "image" }
        val base = sanitizeMediaFileName(title).stripExtension(ext).ifBlank { "image" }
        val fileName = if (index == 0) "$base.$ext" else "$base ${index + 1}.$ext"
        val dir = File(context.filesDir, "upload-queue/${item.id}").apply { mkdirs() }
        val dest = File(dir, fileName)
        val requestBuilder = Request.Builder().url(imageUrl)
            .header("User-Agent", DESKTOP_UA)
            .header("Referer", pageUrl)
        if (cookies.isNotBlank()) requestBuilder.header("Cookie", cookies)
        http.newCall(requestBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw ImgVaultException("Image download failed: HTTP ${resp.code} from the image host.")
            }
            if (resp.header("Content-Type").orEmpty().contains("text/html")) {
                throw ImgVaultException("The image link returned a page, not an image file — the post link may have expired. Share it again.")
            }
            val body = resp.body ?: throw ImgVaultException("Image download failed: empty response.")
            val part = File(dir, "$fileName.part")
            body.byteStream().use { input ->
                FileOutputStream(part).use { output -> input.copyTo(output) }
            }
            if (!part.renameTo(dest)) {
                part.delete()
                throw ImgVaultException("Image download failed: could not save the downloaded file.")
            }
        }
        if (!dest.exists() || dest.length() <= 0) {
            dest.delete()
            throw ImgVaultException("Image download failed: the downloaded file is empty.")
        }
        Log.d(tag, "link extraction: downloaded image ${dest.length()} bytes -> $fileName")
        dest
    }

    private fun isLoginWallUrl(url: String): Boolean =
        url.contains("/login", ignoreCase = true) ||
            url.contains("checkpoint", ignoreCase = true)

    /** The page redirected to a login wall — no media HTML to parse at all. */
    private class LoginWallException : Exception()
}

/** A yt-dlp run failed: `combined` is the full stdout+stderr for classification; the message is the tail. */
private class YtDlpFailure(val combined: String) : Exception(combined.takeLast(1000))

/** One cookie for the yt-dlp Netscape file — the extension's `BrowserCookie` shape. */
data class BrowserCookie(
    val domain: String,
    val hostOnly: Boolean,
    val path: String,
    val secure: Boolean,
    val expirationDate: Long,
    val name: String,
    val value: String,
)

/** A 2nd-method resolve: the direct media URL plus the name/title for the queue row. */
data class ResolvedMedia(
    val mediaUrl: String,
    val fileName: String,
    val pageTitle: String,
)

/**
 * One <img> on the rendered page, with its size, the href of the
 * anchor wrapping it (a post photo links to its photo viewer; a
 * suggested post's photo links to that other post), and its
 * document-top offset. Size alone never identifies the post photo —
 * a suggested/related post below can render bigger (1.0.98).
 */
data class RenderedImage(
    val src: String,
    val width: Int,
    val height: Int,
    val anchorHref: String = "",
    val topPx: Int = -1,
)

/** What the rendered page exposed: video/audio srcs + media URLs from the HTML. */
data class ScrapedMedia(
    val title: String,
    val mediaUrls: List<String>,
    val htmlUrls: List<String>,
    val scrapeError: String = "",
    val metaImages: List<String> = emptyList(),
    val contentImages: List<RenderedImage> = emptyList(),
    /** Final URL after redirects (a share link lands on the post). */
    val pageUrl: String = "",
)

/** A TeraBox link's file pointers, parsed out of its URL. */
data class TeraBoxTarget(
    val path: String,
    val fsId: String,
    val fileName: String,
)

/** The host of a URL, or "" when it has none — for error messages, never for logic. */
fun hostOf(url: String): String = try {
    URL(url).host
} catch (_: Exception) {
    ""
}

/**
 * Mirror rewrite, ported as-is from `main.rs` `rewrite_mirror_url`:
 * ukdevilz.com/watch/{owner}_{id} → https://vk.com/video{owner}_{id}.
 * The mirror's own videofile endpoint returns stale links (Cloudflare
 * challenge / 404); upstream resolves cleanly.
 */
fun rewriteMirrorUrl(url: String): String {
    val lowered = url.lowercase()
    val afterScheme = lowered.substringAfter("://", "")
    val host = afterScheme.substringBefore('/').substringAfterLast('@').substringBefore(':')
    if (host != "ukdevilz.com" && !host.endsWith(".ukdevilz.com")) return url
    val path = afterScheme.substringBefore('?').substringBefore('#')
    val videoId = when {
        path.startsWith("ukdevilz.com/watch/") -> path.removePrefix("ukdevilz.com/watch/")
        path.startsWith("www.ukdevilz.com/watch/") -> path.removePrefix("www.ukdevilz.com/watch/")
        else -> return url
    }.trimEnd('/')
    if (videoId.isEmpty() || !videoId.all { it.isDigit() || it == '-' || it == '_' }) return url
    return "https://vk.com/video$videoId"
}

/**
 * Cookie domains for a URL, ported as-is from background.js
 * `cookieDomainsForUrl`: the host + every parent domain, dot-prefixed;
 * YouTube also gets .google.com.
 */
fun cookieDomainsForUrl(targetUrl: String = ""): List<String> {
    val domains = linkedSetOf<String>()
    val host = try {
        URL(targetUrl).host.lowercase()
    } catch (_: Exception) {
        ""
    }
    if (host.isNotEmpty()) {
        val labels = host.split('.').filter { it.isNotEmpty() }
        for (i in 0 until labels.size - 1) {
            domains += "." + labels.subList(i, labels.size).joinToString(".")
        }
    }
    if (host.isEmpty() || host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")) {
        domains += ".youtube.com"
        domains += ".google.com"
    }
    return domains.toList()
}

/**
 * The temp Netscape cookie file, ported as-is from `main.rs`
 * `write_temp_cookies_file`: `# Netscape HTTP Cookie File` header,
 * tab-separated domain / subdomain-flag / path / secure / expiry /
 * name / value, expiry clamped at 0. Null when there are no cookies.
 * The caller deletes the file after the download.
 */
fun writeNetscapeCookiesFile(cookies: List<BrowserCookie>, dir: File): File? {
    if (cookies.isEmpty()) return null
    val file = File(dir, "imgvault-yt-dlp-cookies-${System.currentTimeMillis()}.txt")
    val text = buildString {
        append("# Netscape HTTP Cookie File\n# Generated by ImgVault\n")
        for (cookie in cookies) {
            append(cookie.domain).append('\t')
            append(if (cookie.hostOnly) "FALSE" else "TRUE").append('\t')
            append(cookie.path).append('\t')
            append(if (cookie.secure) "TRUE" else "FALSE").append('\t')
            append(cookie.expirationDate.coerceAtLeast(0)).append('\t')
            append(cookie.name).append('\t').append(cookie.value).append('\n')
        }
    }
    file.writeText(text)
    return file
}

/**
 * Pick the direct media URL out of a rendered-page scrape, ported
 * as-is from background.js `pickDirectMediaCandidate`: video/source
 * tags first, highest resolution-tagged mp4 wins, then any mp4, then
 * HLS/m3u8, then other.
 */
fun pickDirectMediaCandidate(scraped: ScrapedMedia): String? {
    val normalize = { u: String -> u.replace("&amp;", "&").trim() }
    val all = (scraped.mediaUrls + scraped.htmlUrls)
        .map(normalize)
        .filter { it.startsWith("http", ignoreCase = true) }
        .distinct()
    val mp4 = all.filter { Regex("""\.mp4(\?|#|$)""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
    val hls = all.filter { Regex("""\.m3u8(\?|#|$)""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
    val other = all.filter { it !in mp4 && it !in hls }
    return bestByResolution(mp4) ?: bestByResolution(hls) ?: bestByResolution(other)
}

/**
 * The CookieManager setCookie value for one BrowserCookie: "name=value"
 * plus the Domain attribute when the cookie is not host-only (a
 * dot-domain cookie must cover subdomains), the Path, and Secure.
 * Pure so the shape is pinned by tests — a wrong Domain here loads the
 * page logged-out. The seed URL's host is what the jar checks the
 * Domain against; a dot-domain value covers the host and its
 * subdomains.
 */
fun webViewCookieString(cookie: BrowserCookie): String {
    val sb = StringBuilder()
    sb.append(cookie.name).append('=').append(cookie.value)
    if (!cookie.hostOnly && cookie.domain.isNotBlank()) {
        sb.append("; Domain=").append(cookie.domain)
    }
    if (cookie.path.isNotBlank()) sb.append("; Path=").append(cookie.path)
    if (cookie.secure) sb.append("; Secure")
    return sb.toString()
}

/** A rendered <img> smaller than this on either side is chrome, not the post photo. */
const val MIN_RENDERED_IMAGE_SIDE = 200

/** Hosts whose rendered post pages carry suggested/related posts below the post. */
fun isSocialPostHost(host: String): Boolean {
    val h = host.lowercase()
    return h == "facebook.com" || h.endsWith(".facebook.com") ||
        h == "fb.watch" || h == "instagram.com" || h.endsWith(".instagram.com")
}

/** The file name stem of an image URL — the identity of the photo across CDN size variants. */
fun imageFileStem(url: String): String =
    url.substringBefore('?').substringBefore('#').substringAfterLast('/')

/**
 * Same photo, several meta families (og:image + twitter:image are
 * usually one photo at two sizes): collapse same-stem variants to
 * the largest declared size, keep first-seen order. Distinct stems
 * (a carousel) all stand.
 */
fun dedupeSameStemImages(urls: List<String>): List<String> {
    val bestByStem = linkedMapOf<String, String>()
    for (url in urls) {
        val stem = imageFileStem(url)
        val current = bestByStem[stem]
        if (current == null || cdnImageSizeSide(url) > cdnImageSizeSide(current)) {
            bestByStem[stem] = url
        }
    }
    return bestByStem.values.toList()
}

/** Content <img>s that could be a post photo: no chrome, no tiny images. */
private fun usableContentImages(scraped: ScrapedMedia): List<RenderedImage> {
    val normalize = { u: String -> unescapeJsonUrl(u).trim() }
    val bad = Regex("""sprite|icon|logo|avatar|emoji|rsrc\.php|static\.xx\.fbcdn\.net""", RegexOption.IGNORE_CASE)
    return scraped.contentImages.filter { img ->
        val src = normalize(img.src)
        src.startsWith("http", ignoreCase = true) &&
            !src.startsWith("data:", ignoreCase = true) &&
            !src.substringBefore('?').substringBefore('#').endsWith(".svg", ignoreCase = true) &&
            !bad.containsMatchIn(src) &&
            img.width >= MIN_RENDERED_IMAGE_SIDE && img.height >= MIN_RENDERED_IMAGE_SIDE
    }
}

/**
 * Image URLs out of a rendered-page scrape, in the order to download.
 *
 * The meta image (og:image) is the anchor: it names THIS post's
 * photo. 1.0.82 let a small single meta (IG 366px crop) lose to the
 * largest rendered content image with no identity check — on a
 * Facebook post page that largest image can be a suggested/related
 * post below, and the wrong image uploaded (user bug, 1.0.98). A
 * content image may now only replace the meta when it is the SAME
 * file (same stem) at a larger size. Several meta images = a
 * carousel — meta order stands, same-stem variants collapsed.
 *
 * No meta at all: on Facebook/Instagram the post photo is the large
 * image wrapped in a photo-viewer anchor (`/photo/…fbid=…`,
 * `/photos/…`); suggested posts link to their own post instead.
 * Without such an anchor, several distinct large images are
 * ambiguous — empty here, and [renderedImageAmbiguity] names it so
 * extraction fails loudly instead of uploading a guess. Other
 * sites keep the largest-content-image rule (article hero).
 * Capped at MAX_LINK_IMAGES.
 */
fun pickRenderedImageCandidates(scraped: ScrapedMedia): List<String> {
    val normalize = { u: String -> unescapeJsonUrl(u).trim() }
    val meta = dedupeSameStemImages(
        scraped.metaImages
            .map(normalize)
            .filter { it.startsWith("http", ignoreCase = true) }
            .distinct(),
    ).take(MAX_LINK_IMAGES)
    val filteredContent = usableContentImages(scraped)
    if (meta.isNotEmpty()) {
        if (meta.size == 1) {
            val metaSide = cdnImageSizeSide(meta.first())
            if (metaSide in 1 until 720) {
                val sameFileLarger = filteredContent
                    .filter {
                        imageFileStem(normalize(it.src)) == imageFileStem(meta.first()) &&
                            it.width >= 720
                    }
                    .maxByOrNull { it.width * it.height }
                if (sameFileLarger != null) return listOf(normalize(sameFileLarger.src))
            }
        }
        return meta
    }
    if (filteredContent.isEmpty()) return emptyList()
    if (isSocialPostHost(hostOf(scraped.pageUrl))) {
        val photoAnchored = filteredContent.filter { img ->
            val href = img.anchorHref.lowercase()
            "/photo/" in href || "/photos/" in href || "fbid=" in href
        }
        if (photoAnchored.isNotEmpty()) {
            // The post's own photo sits highest on the page; a
            // suggested post's photo-viewer link is further down.
            val topmost = photoAnchored.minWithOrNull(
                compareBy<RenderedImage> { if (it.topPx < 0) Int.MAX_VALUE else it.topPx }
                    .thenByDescending { it.width * it.height },
            )!!
            return listOf(normalize(topmost.src))
        }
        val distinctLarge = filteredContent
            .map { imageFileStem(normalize(it.src)) }
            .distinct()
        if (distinctLarge.size > 1) return emptyList()
    }
    return filteredContent
        .sortedByDescending { it.width * it.height }
        .map { normalize(it.src) }
        .distinct()
        .take(1)
}

/**
 * Why a rendered scrape yielded no image despite large content
 * images on the page, or null when it simply had none. Extraction
 * throws this loudly — uploading a guessed suggested-post image is
 * worse than failing (1.0.98).
 */
fun renderedImageAmbiguity(scraped: ScrapedMedia): String? {
    if (scraped.metaImages.any { it.startsWith("http", ignoreCase = true) }) return null
    if (!isSocialPostHost(hostOf(scraped.pageUrl))) return null
    val usable = usableContentImages(scraped)
    // A photo-viewer anchor ties an image to a post — that pick is
    // anchored, not ambiguous.
    if (usable.any { img ->
            val href = img.anchorHref.lowercase()
            "/photo/" in href || "/photos/" in href || "fbid=" in href
        }
    ) {
        return null
    }
    val distinctLarge = usable
        .map { imageFileStem(unescapeJsonUrl(it.src).trim()) }
        .distinct()
    if (distinctLarge.size <= 1) return null
    return "the rendered ${hostOf(scraped.pageUrl)} page showed ${distinctLarge.size} large " +
        "images and none could be tied to this post (no og:image, no photo link) — " +
        "refusing to guess a suggested post's image. Share the image file itself instead."
}

private fun resolutionOf(u: String): Int {
    val stem = u.substringBefore('?').substringBefore('#')
    return Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(stem)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
}

private fun bestByResolution(list: List<String>): String? =
    list.sortedByDescending { resolutionOf(it) }.firstOrNull()

/** Short host+path for the log — the extension's `describeUrl`. */
fun describeUrl(value: String): String {
    return try {
        val parsed = URL(value)
        val body = "${parsed.host}${parsed.path}".take(160)
        if (parsed.query != null) "$body (signed query)" else body
    } catch (_: Exception) {
        value.take(160)
    }
}

/** Last path segment of a URL — the file name for a resolved direct URL. */
fun mediaBaseName(url: String): String =
    url.substringBefore('?').substringBefore('#').substringAfterLast('/').ifBlank { "video" }

/** `main.rs` `should_retry_extraction`: a page the site served unreadable, or a 403 — retry up to 2 more times. */
fun shouldRetryExtraction(attempt: Int, combined: String): Boolean {
    val lower = combined.lowercase()
    return attempt < 2 &&
        ("unable to extract universal data for rehydration" in lower || "http error 403" in lower)
}

/** background.js `[RETRY_WITH_BEST_FORMAT]`: a 403 on the video CDN means higher format restrictions. */
fun isRetryWithBestFailure(combined: String): Boolean =
    Regex("""googlevideo.*403|403.*googlevideo|HTTP Error 403.*fragment""", RegexOption.IGNORE_CASE)
        .containsMatchIn(combined)

/** The merge failed because ffmpeg could not run — a single-stream `best` needs no merge. */
fun isFfmpegFailure(combined: String): Boolean {
    val lower = combined.lowercase()
    return "ffmpeg" in lower && ("not found" in lower || "failed" in lower || "error" in lower)
}

/** background.js `isBrowserChallengeFailure`: yt-dlp could not download the page (403). */
fun isBrowserChallengeFailure(message: String?): Boolean {
    val text = message.orEmpty()
    return text.contains("unable to download webpage", ignoreCase = true) && text.contains("403")
}

/** background.js `isTeraBoxUnsupportedFailure`. */
fun isTeraBoxUnsupportedFailure(url: String, message: String?): Boolean {
    if (!isTeraBoxUrl(url)) return false
    val text = message.orEmpty()
    return text.contains("unsupported url", ignoreCase = true) ||
        text.contains("unable to download webpage", ignoreCase = true) ||
        text.contains("403") || text.contains("400")
}

/** background.js `isSunoUnsupportedFailure`. */
fun isSunoUnsupportedFailure(url: String, message: String?): Boolean {
    if (!isSunoUrl(url)) return false
    val text = message.orEmpty()
    return text.contains("liability", ignoreCase = true) ||
        text.contains("not supported", ignoreCase = true) ||
        text.contains("unsupported", ignoreCase = true) ||
        text.contains("unable to download", ignoreCase = true) ||
        text.contains("403") || text.contains("400")
}

private val TERABOX_DOMAINS_RE =
    Regex("""(^|\.)(terabox\.com|1024tera\.com|teraboxapp\.com|freeterabox\.com|tibibox\.com|4funbox\.com|mirrobox\.com|nephobox\.com)$""", RegexOption.IGNORE_CASE)

/** `teraBoxApi.js` `isTeraBoxUrl`. */
fun isTeraBoxUrl(url: String): Boolean = try {
    TERABOX_DOMAINS_RE.containsMatchIn(URL(url).host)
} catch (_: Exception) {
    false
}

// Suno host / song-id helpers live in SunoApi.kt (parity #9).

/**
 * A TeraBox link's file pointers (`teraBoxApi.js`
 * `resolveTeraBoxDownloadTarget`): `?path=`, `?fidlist=` (JSON array),
 * `?fs_id`, `?file_id`, the dlink `?fid=`, or a media file name as the
 * last path segment. Null when the link carries none of them.
 */
fun parseTeraBoxTarget(url: String): TeraBoxTarget? {
    val parsed = runCatching { URL(url) }.getOrNull() ?: return null
    val params = parsed.query.orEmpty().split('&').mapNotNull { part ->
        val eq = part.indexOf('=')
        if (eq < 0) null
        else part.substring(0, eq) to runCatching {
            URLDecoder.decode(part.substring(eq + 1), "UTF-8")
        }.getOrDefault(part.substring(eq + 1))
    }.toMap()
    val path = params["path"].orEmpty()
    var fsId = ""
    params["fidlist"]?.let { raw ->
        runCatching {
            val first = Json.parseToJsonElement(raw).jsonArray.firstOrNull()?.jsonPrimitive?.content
            if (!first.isNullOrBlank()) fsId = first
        }
    }
    if (fsId.isEmpty()) fsId = params["fs_id"].orEmpty()
    if (fsId.isEmpty()) fsId = params["file_id"].orEmpty()
    if (fsId.isEmpty()) fsId = TeraBoxClient.fsIdFromUrl(url)
    var fileName = ""
    val last = parsed.path.split('/').filter { it.isNotEmpty() }.lastOrNull().orEmpty()
    if (Regex(""".+\.(mp4|mkv|webm|mov|m4v|avi|ts)$""", RegexOption.IGNORE_CASE).matches(last)) {
        fileName = runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
    }
    if (path.isEmpty() && fsId.isEmpty() && fileName.isEmpty()) return null
    return TeraBoxTarget(path, fsId, fileName)
}

/**
 * Does this URL promise a video? Reel/watch/shorts paths are
 * video-only surfaces — extraction failure there must fail loudly,
 * never degrade to the og:image poster (user bug, 1.0.81: an
 * Instagram reel landed as "Instagram.webp"). Ambiguous post URLs
 * (instagram.com/p/…, facebook.com/share/p/…) can be photo posts,
 * so they keep the image fallback.
 */
fun urlExpectsVideo(url: String): Boolean {
    val parsed = try {
        java.net.URI(url)
    } catch (_: Exception) {
        return false
    }
    val host = parsed.host.orEmpty().lowercase().removePrefix("www.").removePrefix("m.")
    val path = parsed.path.orEmpty().lowercase()
    return when {
        host == "instagram.com" ->
            path.startsWith("/reel/") || path.startsWith("/reels/") || path.startsWith("/tv/")
        host == "facebook.com" || host == "fb.watch" ->
            host == "fb.watch" || path.startsWith("/reel/") || path.startsWith("/watch") ||
                path.contains("/videos/")
        host == "youtube.com" || host == "youtu.be" ->
            host == "youtu.be" || path == "/watch" || path.startsWith("/shorts/") ||
                path.startsWith("/live/")
        host == "tiktok.com" -> path.contains("/video/")
        else -> false
    }
}

/** A direct media URL that is really a video stream, not a poster image. */
fun isDirectVideoUrl(url: String): Boolean {
    // extension must be in the path — a poster.jpg?x=.mp4 query
    // trick must not read as a video
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return listOf(".mp4", ".m3u8", ".mov", ".webm", ".mkv").any { path.endsWith(it) }
}

/**
 * The loud failure for a video link whose video could not be
 * downloaded. Names the cause and the fix; states plainly that the
 * poster image was not saved instead.
 */
fun videoLinkFailureMessage(host: String, combined: String, staleSuffix: String): String {
    val summary = summarizeYtDlpFailure(combined)
    val cookieHint = when {
        host.contains("instagram", ignoreCase = true) ->
            " Instagram login cookies may have expired — push a fresh cookie sync from the extension, then tap Retry."
        host.contains("facebook", ignoreCase = true) ->
            " Facebook login may have expired — log in in Settings / push a fresh cookie sync from the extension, then tap Retry."
        isRestrictedFailure(combined) ->
            " The site wants a logged-in session — push a fresh cookie sync from the extension, then tap Retry."
        else -> " Tap Retry to try again."
    }
    val cause = summary?.let { " $it" }.orEmpty()
    return "This is a video link, but the video could not be downloaded.$cause" +
        " The poster image was NOT saved instead.$cookieHint$staleSuffix"
}

/** The restricted / login-wall case of [summarizeYtDlpFailure]: the post needs a logged-in session. */
fun isRestrictedFailure(combined: String): Boolean {
    val lower = combined.lowercase()
    return "raise_login_required" in lower ||
        "log in for access" in lower ||
        "may not be comfortable for some audiences" in lower ||
        "sign in to confirm your age" in lower ||
        // Instagram's login-wall shapes — without these the
        // cookie-sync-refresh retry never ran for IG (1.0.81)
        "login required" in lower ||
        "empty media response" in lower ||
        "requested content is not available" in lower ||
        Regex("""sign in to confirm you['’]?re not a bot""", RegexOption.IGNORE_CASE)
            .containsMatchIn(combined)
}

/**
 * Summarize a yt-dlp failure into a loud, actionable message
 * (background.js `summarizeNativeDownloadMessage`). Null = no specific
 * cause — the caller falls back to the no-media message.
 */
/** [renderedImageResolve] result: files, or the named reason there are none. */
data class RenderedResolveOutcome(
    val files: List<File>,
    val failureReason: String,
)

/**
 * The extraction failure the user reads when every method ran and
 * none found media — each method named with its own reason, never
 * the old yt-dlp-only "no extractor for this site" line (which hid
 * that the rendered scrape never even opened in the worker
 * re-download path, user bug 2027-01-01).
 */
fun extractionFailureMessage(
    host: String,
    ytDlpReason: String,
    plainReason: String,
    renderedReason: String,
): String =
    "No video or image found on this $host page. Tried: " +
        "yt-dlp ($ytDlpReason); plain page fetch ($plainReason); " +
        "rendered page ($renderedReason). Share the file itself instead."

fun summarizeYtDlpFailure(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    val details = text.lines()
        .filter { line ->
            val trimmed = line.trimStart()
            !trimmed.startsWith("[debug]", ignoreCase = true) &&
                !Regex("""\[\w+\] Extracting URL""", RegexOption.IGNORE_CASE).containsMatchIn(line)
        }.joinToString("\n")
    if (Regex("""raise_login_required|log in for access|may not be comfortable for some audiences|login required|empty media response|requested content is not available""", RegexOption.IGNORE_CASE).containsMatchIn(details)) {
        return "yt-dlp failed. This post is restricted and needs a logged-in session for that site — if it is Facebook, log in in Settings, then share it again."
    }
    if (details.contains("unable to extract universal data for rehydration", ignoreCase = true)) {
        return "yt-dlp failed. The site returned a page it could not read. This is usually temporary, so try again."
    }
    if (isRetryWithBestFailure(details)) {
        return "yt-dlp failed with HTTP 403 on the video CDN, even with the single-stream format. This video may have higher format restrictions."
    }
    if (details.contains("HTTP Error 403", ignoreCase = true)) {
        return "yt-dlp failed. The site refused the request before the download started."
    }
    if (details.contains("sign in to confirm your age", ignoreCase = true)) {
        return "yt-dlp failed. The video appears to require an age-confirmed session."
    }
    if (Regex("""sign in to confirm you['’]?re not a bot""", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
        return "yt-dlp failed. The site is asking for a logged-in session."
    }
    if (text.contains("unable to open for writing", ignoreCase = true)) {
        return "yt-dlp failed. The output file could not be created."
    }
    if (Regex("""cookie (?:file|jar)? ?(?:not found|is empty|expired|invalid|rejected)|failed to (?:load|parse|read) cookies|no cookies found""", RegexOption.IGNORE_CASE).containsMatchIn(details)) {
        return "yt-dlp failed. The cookie file could not be used for this download."
    }
    return null
}

/** First http(s) URL in shared text (captions often carry text around the link). */
fun extractFirstUrl(text: String): String? {
    val m = Regex("""https?://\S+""").find(text) ?: return null
    return m.value.trimEnd('.', ',', ')', ']', '"', '\'')
}

/**
 * Image URLs out of page HTML, in page order — the extension's model
 * (background.js `extractMetaImageFromHtml`): og:image:secure_url,
 * og:image:url, og:image, twitter:image:src, twitter:image,
 * itemprop=image, link rel=image_src, then the first meaningful
 * `<img>` (skipping data: URLs and sprite/icon/logo/avatar/emoji).
 * A photo post can carry several og:image tags, so meta matches are
 * collected (deduped, capped); the `<img>` fallback takes the first
 * one only. Relative URLs resolve against the page URL.
 */
fun extractImageUrlsFromHtml(html: String, baseUrl: String = ""): List<String> {
    val found = linkedSetOf<String>()
    val patterns = listOf(
        Regex("""<meta[^>]+property=["']og:image:secure_url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image:secure_url["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+property=["']og:image:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image:url["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']og:image["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+name=["']twitter:image:src["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+name=["']twitter:image:src["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+name=["']twitter:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+name=["']twitter:image["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+itemprop=["']image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+itemprop=["']image["']""", RegexOption.IGNORE_CASE),
        Regex("""<link[^>]+rel=["']image_src["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
        Regex("""<link[^>]+href=["']([^"']+)["'][^>]+rel=["']image_src["']""", RegexOption.IGNORE_CASE),
    )
    for (pattern in patterns) {
        for (m in pattern.findAll(html)) {
            val url = resolveImageUrl(m.groupValues[1].trim(), baseUrl) ?: continue
            found += url
            if (found.size >= MAX_LINK_IMAGES) return found.toList()
        }
    }
    if (found.isNotEmpty()) {
        // 1.0.82: the same photo often appears in the page JSON at
        // full size while og:image carries the square-cropped
        // thumb. Same file stem + a bigger size token wins.
        // 1.0.98: og:image + twitter:image of the same photo are one
        // image, not two queue rows — collapse same-stem variants.
        return dedupeSameStemImages(
            found.map { preferLargerHtmlVariant(it, html) }.distinct(),
        )
    }
    // 1.0.98: on Facebook/Instagram the first <img> in raw HTML is
    // as likely a suggested post, cover, or comment image as the
    // post photo. No meta = no plain-fetch image there; the
    // rendered page (anchored pick) is the method that can tell.
    if (isSocialPostHost(hostOf(baseUrl))) return emptyList()
    val imgPattern = Regex("""<img[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    for (m in imgPattern.findAll(html)) {
        val raw = m.groupValues[1].trim()
        if (raw.isEmpty() || raw.startsWith("data:")) continue
        if (Regex("""sprite|icon|logo|avatar|emoji""", RegexOption.IGNORE_CASE).containsMatchIn(raw)) continue
        val url = resolveImageUrl(raw, baseUrl) ?: continue
        return listOf(url)
    }
    return emptyList()
}


/**
 * The explicit pixel side a CDN image URL declares in its size
 * tokens (`s366x366`, `p1080x1080`, `stp=dst-jpg_e35_s640x640`),
 * or 0 when it declares none. 1.0.82: this is how a thumbnail
 * meta image is told apart from a full-size one.
 */
fun cdnImageSizeSide(url: String): Int =
    Regex("""[sp](\d{2,5})x(\d{2,5})""")
        .findAll(url)
        .maxOfOrNull { maxOf(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
        ?: 0

/**
 * The uncropped/full-size variant of an IG/FB CDN image URL
 * (1.0.82): the `stp` size + crop tokens (`s366x366`,
 * `c0.08.1080.1080a`, `p1080x1080`) come off, format tokens
 * (`dst-jpg_e35`) stay. Non-CDN URLs return unchanged. A signed
 * URL may refuse the rewrite — callers fall back to the original
 * loudly, so this never loses an image the original would get.
 */
fun fullSizeCdnImageUrl(url: String): String {
    val host = hostOf(url).lowercase()
    if (!host.contains("cdninstagram") && !host.contains("fbcdn")) return url
    val qIndex = url.indexOf('?')
    if (qIndex < 0) return url
    val base = url.substring(0, qIndex)
    val params = url.substring(qIndex + 1).split('&').mapNotNull { param ->
        if (!param.startsWith("stp=")) return@mapNotNull param
        val kept = param.removePrefix("stp=").split('_').filter { token ->
            !Regex("""[sp]\d+x\d+.*""").matches(token) &&
                !Regex("""c[\d.]+a?""").matches(token)
        }
        if (kept.isEmpty()) null else "stp=" + kept.joinToString("_")
    }
    return if (params.isEmpty()) base else base + "?" + params.joinToString("&")
}

/**
 * A meta image URL upgraded to the largest same-file variant the
 * page HTML itself carries (1.0.82): IG embeds `display_url` /
 * srcset entries at 1080px next to a 366px og:image crop, same
 * file stem, bigger size token. No bigger variant = unchanged.
 */
fun preferLargerHtmlVariant(metaUrl: String, html: String): String {
    val stem = metaUrl.substringBefore('?').substringAfterLast('/')
    if (stem.isBlank()) return metaUrl
    val metaSide = cdnImageSizeSide(metaUrl)
    if (metaSide >= 1080) return metaUrl
    val unescaped = unescapeJsonUrl(html)
    var best = metaUrl
    var bestSide = metaSide
    for (m in Regex("""https?://[^\s"'<>\\]+""").findAll(unescaped)) {
        val candidate = m.value.trimEnd('.', ',', ')', ']')
        if (candidate.substringBefore('?').substringAfterLast('/') != stem) continue
        val side = cdnImageSizeSide(candidate)
        if (side > bestSide) {
            best = candidate
            bestSide = side
        }
    }
    return best
}

/** How many images one shared link may queue (a photo post can carry several). */
const val MAX_LINK_IMAGES = 5

/** Resolve a possibly-relative image URL against the page URL. Null when it is not an http(s) URL. */
fun resolveImageUrl(raw: String, baseUrl: String): String? {
    val cleaned = unescapeJsonUrl(raw.trim())
    if (cleaned.isBlank()) return null
    return try {
        val resolved = if (baseUrl.isBlank()) cleaned else URL(URL(baseUrl), cleaned).toString()
        if (resolved.startsWith("http")) resolved else null
    } catch (_: Exception) {
        null
    }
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
fun sanitizeMediaFileName(title: String): String {
    var name = title.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
        .replace(Regex("\\s+"), " ").trim().trimEnd('.', '_', ' ')
    if (name.length > 120) name = name.take(120).trimEnd('.', '_', ' ')
    return name
}

/** Drop a trailing extension that duplicates the download's own extension ("clip.mp4" + "mp4" → "clip"). */
private fun String.stripExtension(ext: String): String =
    if (endsWith(".$ext", ignoreCase = true)) dropLast(ext.length + 1) else this

/** The MIME type for an extracted file — video, audio (a shared audio link) or image. */
fun mimeForExtractedFile(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "mp3" -> "audio/mpeg"
    "m4a" -> "audio/mp4"
    "opus" -> "audio/opus"
    "flac" -> "audio/flac"
    "wav" -> "audio/wav"
    "jpg", "jpeg", "png", "gif", "webp", "avif", "bmp" -> imageMimeForFile(fileName)
    else -> videoMimeForFile(fileName)
}

/** The MIME type for an extracted video file, from its extension. */
fun videoMimeForFile(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "mov" -> "video/quicktime"
    "webm" -> "video/webm"
    "mkv" -> "video/x-matroska"
    else -> "video/mp4"
}

/** The MIME type for an extracted image file, from its extension. */
fun imageMimeForFile(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "avif" -> "image/avif"
    "bmp" -> "image/bmp"
    else -> "image/jpeg"
}

/** True when the file name looks like an image (by extension). */
fun isImageFileName(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase() in
        setOf("jpg", "jpeg", "png", "gif", "webp", "avif", "bmp")

/**
 * A link share after extraction: the downloaded file is attached to
 * the queue row and the row goes back to QUEUED — it WAITS for the
 * user to pick a destination (and the vault) in the modal. This
 * function starts NO upload; that is the 1.0.46 change, and the unit
 * test pins it: an extracted link must never leave the queue on its
 * own. Images default to ImgBB (the extension's image host), videos
 * to TeraBox — the caller passes the kind it extracted.
 */
fun completeLinkExtraction(
    item: QueuedUpload,
    file: File,
    mimeType: String = mimeForExtractedFile(file.name),
    defaultDestination: UploadDestination = UploadDestination.TERABOX,
): QueuedUpload = item.copy(
    fileName = file.name,
    mimeType = mimeType,
    sizeBytes = file.length(),
    localFileName = file.name,
    title = file.nameWithoutExtension,
    // the pre-download multi-host pick survives extraction (#7);
    // only a row with no pick takes the kind default
    destination = item.destinations.firstOrNull() ?: defaultDestination,
    destinations = item.destinations.ifEmpty { listOf(defaultDestination) },
    status = UploadStatus.QUEUED,
    mimeTypeSource = "File extension",
)

/**
 * What the creation-time link scrape found (parity #4): the page
 * title and og preview, and which method found the preview —
 * "plain-fetch", "rendered-page", or "none" (saved without one,
 * the tile heal retries). Empty title/preview are honest empties.
 */
data class LinkSavePreview(
    val title: String,
    val previewImageUrl: String,
    val method: String,
)
