package com.imgvault.app.data.link

import android.util.Log
import com.imgvault.app.core.coroutines.runCatchingCancellable
import com.imgvault.app.data.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** What one refresh attempt did. */
sealed interface LinkPreviewRefreshResult {
    /** the fresh URL was stored (and the retry gate dropped); [method] names the chain step that found it */
    data class Updated(val url: String, val method: String = "plain-fetch") : LinkPreviewRefreshResult

    /** nothing stored; re-scraping is suppressed until [retryAt]; [reason] is the tile-ready note */
    data class Gated(val retryAt: Long, val reason: String) : LinkPreviewRefreshResult

    /** the item is still inside its 7-day retry window */
    data object AlreadyGated : LinkPreviewRefreshResult

    /** this item already had its one refresh this session */
    data object AlreadyClaimed : LinkPreviewRefreshResult

    /** nothing stored, no gate set — [reason] names the exact failure class */
    data class Failed(val reason: String) : LinkPreviewRefreshResult
}

/**
 * The self-healing link-preview refresh — the Android half of the
 * extension's `background.js` `refreshLinkPreview` (2.19.38), plus
 * the rendered-page second method (1.0.65).
 *
 * Failure-triggered only: the UI calls this when a link card's preview
 * image errors (or none was ever stored) — never on gallery open,
 * never in bulk. The chain, each step labelled in the log:
 *
 *   1. plain fetch — the page is re-fetched and the SAME save-time
 *      extractor runs ([extractMetaImageFromHtml] — never a second
 *      parser);
 *   2. rendered page (second method) — when the plain fetch found
 *      nothing usable, the caller-supplied [RenderedPreviewOutcome]
 *      scrape runs the 1.0.58 invisible-WebView machinery, because a
 *      plain fetch sees a JS/login shell on sites like Facebook and
 *      the og:image simply is not in that HTML. The Dec 4 link tile
 *      sat on "No preview image found on the page" for exactly this
 *      reason: the heal only ever ran step 1.
 *
 * The plan from [planLinkPreviewRefresh] decides whether a found URL
 * is stored or the item is gated for 7 days. The gate is set only on
 * a proven no-image verdict (a page that loaded, plain or rendered,
 * with no usable image — or one still serving the dead URL). A fetch
 * or scrape FAILURE is not a verdict: nothing is written, no gate is
 * set, and the result names the failure class so the tile can say
 * exactly what happened.
 *
 * The favicon is deliberately NOT a chain step: it already renders
 * small in the tile corner, and stretching a 16px icon across the
 * tile would look broken — the loud reason stays instead.
 *
 * [force] is the manual Retry: it bypasses the session claim and the
 * 7-day gate, so tapping Retry really re-runs the whole chain
 * (before 1.0.65 it re-ran into AlreadyClaimed and did nothing).
 *
 * The Neon writes arrive as callbacks so this class stays testable
 * with a fake [OkHttpClient] — the app wires them to
 * `GalleryRepository.saveLinkPreview` / `setLinkPreviewRetryGate`.
 * The rendered scrape arrives per call because it needs the
 * caller's Activity context to attach its WebView.
 */
class LinkPreviewRefresher(
    private val http: OkHttpClient,
    private val onUpdate: suspend (itemId: String, previewUrl: String) -> Unit,
    private val onGate: suspend (itemId: String, retryAtMs: Long) -> Unit,
) {
    // Item ids already refreshed in this process. A URL can come back, so
    // nothing is persisted — a fresh launch may dispatch again, subject
    // to the stored retry gate. (Extension: module-level claimedRefreshIds.)
    private val claimedIds = mutableSetOf<String>()
    private val inFlightIds = mutableSetOf<String>()

    suspend fun refresh(
        item: MediaItem,
        failedUrl: String = "",
        force: Boolean = false,
        renderedScrape: (suspend (pageUrl: String) -> RenderedPreviewOutcome)? = null,
    ): LinkPreviewRefreshResult {
        val id = item.id.trim()
        if (id.isEmpty()) return LinkPreviewRefreshResult.Failed("Item id is required")
        if (!force && isLinkPreviewRefreshGated(item)) {
            return LinkPreviewRefreshResult.AlreadyGated
        }
        synchronized(claimedIds) {
            if (!force && claimedIds.contains(id)) {
                return LinkPreviewRefreshResult.AlreadyClaimed
            }
            claimedIds.add(id)
        }
        synchronized(inFlightIds) {
            if (inFlightIds.contains(id)) return LinkPreviewRefreshResult.AlreadyClaimed
            inFlightIds.add(id)
        }
        try {
            return refreshNow(item, failedUrl, renderedScrape)
        } finally {
            synchronized(inFlightIds) { inFlightIds.remove(id) }
        }
    }

    private suspend fun refreshNow(
        item: MediaItem,
        failedUrl: String,
        renderedScrape: (suspend (pageUrl: String) -> RenderedPreviewOutcome)?,
    ): LinkPreviewRefreshResult {
        val target = (item.linkUrl.ifEmpty { item.sourcePageUrl }).trim()
        if (target.isEmpty()) {
            return LinkPreviewRefreshResult.Failed("This link has no page URL to re-scrape")
        }

        // Step 1: plain fetch + the save-time extractor.
        var plainFailure: String
        var plainLoaded = false
        val plain = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val request = Request.Builder()
                    .url(target)
                    .header("User-Agent", DESKTOP_USER_AGENT)
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        PlainFetch.Failed("page responded HTTP ${response.code}")
                    } else {
                        PlainFetch.Loaded(
                            extractMetaImageFromHtml(
                                response.body?.string().orEmpty(),
                                response.request.url.toString(),
                            ),
                        )
                    }
                }
            }.getOrElse { error ->
                PlainFetch.Failed(
                    "page unreachable: ${error.message ?: error::class.java.simpleName}",
                )
            }
        }
        when (plain) {
            is PlainFetch.Loaded -> {
                plainLoaded = true
                when (val plan = planLinkPreviewRefresh(item, plain.extractedUrl, failedUrl)) {
                    is LinkPreviewPlan.Update -> {
                        Log.i(TAG, "link preview: [plain-fetch] healed ${item.id}")
                        onUpdate(item.id, plan.url)
                        return LinkPreviewRefreshResult.Updated(plan.url, "plain-fetch")
                    }
                    is LinkPreviewPlan.Gate -> plainFailure = when (plan.reason) {
                        "same-as-stored" -> "page still serves the preview image that failed to load"
                        else -> "no preview image in the page HTML"
                    }
                }
            }
            is PlainFetch.Failed -> plainFailure = plain.reason
        }
        Log.w(TAG, "link preview: [plain-fetch] nothing usable for ${item.id}: $plainFailure")

        // Step 2 (second method, labelled): the rendered page. Only
        // when the caller can attach a WebView; without it the plain
        // verdict stands exactly as before 1.0.65.
        if (renderedScrape == null) {
            return if (plainLoaded) {
                val retryAt = System.currentTimeMillis() + LINK_PREVIEW_RETRY_MS
                onGate(item.id, retryAt)
                LinkPreviewRefreshResult.Gated(
                    retryAt,
                    linkPreviewFailureNote(plainFailure, null),
                )
            } else {
                LinkPreviewRefreshResult.Failed(
                    "Preview refresh failed: $plainFailure",
                )
            }
        }
        Log.i(TAG, "link preview: [rendered-page] second method for ${item.id}")
        val rendered = runCatchingCancellable { renderedScrape(target) }
            .getOrElse { error ->
                RenderedPreviewOutcome.Failed(
                    error.message ?: error::class.java.simpleName,
                )
            }
        return when (rendered) {
            is RenderedPreviewOutcome.Found -> {
                when (val plan = planLinkPreviewRefresh(item, rendered.url, failedUrl)) {
                    is LinkPreviewPlan.Update -> {
                        Log.i(TAG, "link preview: [rendered-page] healed ${item.id}")
                        onUpdate(item.id, plan.url)
                        LinkPreviewRefreshResult.Updated(plan.url, "rendered-page")
                    }
                    is LinkPreviewPlan.Gate -> {
                        onGate(item.id, plan.retryAt)
                        LinkPreviewRefreshResult.Gated(
                            plan.retryAt,
                            linkPreviewFailureNote(plainFailure, rendered),
                        )
                    }
                }
            }
            RenderedPreviewOutcome.NoImage -> {
                // A page that rendered with no usable image is a
                // proven no-image verdict — gate it, with the plain
                // failure named beside it.
                val retryAt = System.currentTimeMillis() + LINK_PREVIEW_RETRY_MS
                onGate(item.id, retryAt)
                LinkPreviewRefreshResult.Gated(
                    retryAt,
                    linkPreviewFailureNote(plainFailure, rendered),
                )
            }
            is RenderedPreviewOutcome.Failed -> {
                // Not a verdict: no gate, the next session (or a
                // manual Retry) re-runs the chain.
                Log.w(
                    TAG,
                    "link preview: [rendered-page] scrape failed for " +
                        "${item.id}: ${rendered.reason}",
                )
                LinkPreviewRefreshResult.Failed(
                    linkPreviewFailureNote(plainFailure, rendered),
                )
            }
        }
    }

    private sealed interface PlainFetch {
        data class Loaded(val extractedUrl: String) : PlainFetch
        data class Failed(val reason: String) : PlainFetch
    }

    private companion object {
        const val TAG = "ImgVault"

        // og tags are served to any client, but some pages serve a bot wall
        // to a bare OkHttp UA — the desktop UA is what the extension's
        // browser fetch sends, so the re-scrape sees the same page.
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
