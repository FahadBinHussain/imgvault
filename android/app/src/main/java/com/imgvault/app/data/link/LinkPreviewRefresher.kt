package com.imgvault.app.data.link

import com.imgvault.app.data.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** A link-preview refresh failed — the page could not be fetched, so nothing was written and no gate was set. */
class LinkPreviewRefreshException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What one refresh attempt did. */
sealed interface LinkPreviewRefreshResult {
    /** the fresh URL was stored (and the retry gate dropped) */
    data class Updated(val url: String) : LinkPreviewRefreshResult

    /** nothing stored; re-scraping is suppressed until [retryAt] */
    data class Gated(val retryAt: Long, val reason: String) : LinkPreviewRefreshResult

    /** the item is still inside its 7-day retry window */
    data object AlreadyGated : LinkPreviewRefreshResult

    /** this item already had its one refresh this session */
    data object AlreadyClaimed : LinkPreviewRefreshResult
}

/**
 * The self-healing link-preview refresh — the Android half of the
 * extension's `background.js` `refreshLinkPreview` (2.19.38).
 *
 * Failure-triggered only: the UI calls this when a link card's preview
 * image errors and no cached copy exists — never on gallery open, never
 * in bulk. The page is re-fetched and the SAME save-time extractor runs
 * ([extractMetaImageFromHtml] — never a second parser); the plan from
 * [planLinkPreviewRefresh] decides whether the fresh URL is stored or
 * the item is gated for 7 days.
 *
 * The Neon writes arrive as callbacks so this class stays testable with
 * a fake [OkHttpClient] — the app wires them to
 * `GalleryRepository.saveLinkPreview` / `setLinkPreviewRetryGate`.
 * A page FETCH failure throws [LinkPreviewRefreshException]: nothing is
 * written and no gate is set, so the item can re-scrape next session.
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

    suspend fun refresh(item: MediaItem, failedUrl: String = ""): LinkPreviewRefreshResult {
        val id = item.id.trim()
        if (id.isEmpty()) throw LinkPreviewRefreshException("Item id is required")
        if (isLinkPreviewRefreshGated(item)) return LinkPreviewRefreshResult.AlreadyGated
        synchronized(claimedIds) {
            if (claimedIds.contains(id)) return LinkPreviewRefreshResult.AlreadyClaimed
            claimedIds.add(id)
        }
        synchronized(inFlightIds) {
            if (inFlightIds.contains(id)) return LinkPreviewRefreshResult.AlreadyClaimed
            inFlightIds.add(id)
        }
        try {
            return refreshNow(item, failedUrl)
        } finally {
            synchronized(inFlightIds) { inFlightIds.remove(id) }
        }
    }

    private suspend fun refreshNow(item: MediaItem, failedUrl: String): LinkPreviewRefreshResult =
        withContext(Dispatchers.IO) {
            val target = (item.linkUrl.ifEmpty { item.sourcePageUrl }).trim()
            if (target.isEmpty()) {
                throw LinkPreviewRefreshException("Item ${item.id} has no link URL to re-scrape")
            }
            val request = Request.Builder()
                .url(target)
                .header("User-Agent", DESKTOP_USER_AGENT)
                .get()
                .build()
            val (finalUrl, html) = try {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw LinkPreviewRefreshException(
                            "Failed to fetch link page: ${item.linkTargetUrl} responded ${response.code}",
                        )
                    }
                    response.request.url.toString() to (response.body?.string().orEmpty())
                }
            } catch (error: LinkPreviewRefreshException) {
                throw error
            } catch (error: Exception) {
                throw LinkPreviewRefreshException(
                    "Failed to fetch link page ${item.linkTargetUrl}: ${error.message ?: error::class.java.simpleName}",
                    error,
                )
            }
            val extracted = extractMetaImageFromHtml(html, finalUrl)
            when (val plan = planLinkPreviewRefresh(item, extracted, failedUrl)) {
                is LinkPreviewPlan.Update -> {
                    onUpdate(item.id, plan.url)
                    LinkPreviewRefreshResult.Updated(plan.url)
                }
                is LinkPreviewPlan.Gate -> {
                    onGate(item.id, plan.retryAt)
                    LinkPreviewRefreshResult.Gated(plan.retryAt, plan.reason)
                }
            }
        }

    private companion object {
        // og tags are served to any client, but some pages serve a bot wall
        // to a bare OkHttp UA — the desktop UA is what the extension's
        // browser fetch sends, so the re-scrape sees the same page.
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
