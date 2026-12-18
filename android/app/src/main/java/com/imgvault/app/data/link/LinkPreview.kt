package com.imgvault.app.data.link

import com.imgvault.app.data.model.MediaItem
import java.net.URL

/**
 * Self-healing link previews — a port of the extension's
 * `nextgen-extension/src/utils/linkPreviewRefresh.js` (2.19.38) plus the
 * save-time extractor it re-runs (`background.js`
 * `extractMetaImageFromHtml`).
 *
 * A stored og:image URL is a hotlink to someone else's server — it rots.
 * The fix is automatic, in the same shape as the extension:
 *
 *   - failure-triggered ONLY: nothing runs on gallery open, no bulk
 *     refresh — one item's page is fetched only after its preview failed
 *     to load.
 *   - at most ONE refresh per item per session (the refresher's claim
 *     set) and one in flight per item.
 *   - a page with no usable image sets `extra_metadata.linkPreviewRetryAt`
 *     (now + 7 days) and the item is NOT re-scraped until it passes.
 *   - a URL the refresh just proved dead is never stored: when the fresh
 *     extraction returns the same URL that failed (or the stored one),
 *     the item is gated instead of re-written.
 *   - a page FETCH failure (site down, non-2xx) is not a no-image
 *     verdict: nothing is written and no gate is set, so the item can
 *     re-scrape next session.
 *
 * Everything here is pure — no I/O — so the unit tests pin it without a
 * network. [LinkPreviewRefresher] owns the fetch + the Neon writes.
 */

/** How long a no-image verdict suppresses re-scraping for one item. */
const val LINK_PREVIEW_RETRY_MS: Long = 7L * 24 * 60 * 60 * 1000

/** extra_metadata key holding the retry timestamp (epoch ms). */
const val LINK_PREVIEW_RETRY_EXTRA_KEY = "linkPreviewRetryAt"

/** Is this item inside its retry window — i.e. must it NOT be re-scraped yet? */
fun isLinkPreviewRefreshGated(item: MediaItem, now: Long = System.currentTimeMillis()): Boolean {
    val retryAt = item.linkPreviewRetryAt ?: return false
    return retryAt > now
}

/** What a re-scrape result means for an item. */
sealed interface LinkPreviewPlan {
    /** store the fresh URL (and drop the retry gate) */
    data class Update(val url: String) : LinkPreviewPlan

    /** do not store; suppress re-scraping until [retryAt] */
    data class Gate(val retryAt: Long, val reason: String) : LinkPreviewPlan
}

/**
 * What the rendered-page second method found. The plain fetch sees a
 * JS/login shell on sites like Facebook — no og:image in the HTML at
 * all — while the rendered page (invisible WebView, seeded cookies,
 * the 1.0.58 `scrapeRenderedPage` machinery) has the real image.
 * The refresher runs this only when the plain fetch found nothing
 * usable, and labels it in the log — never a silent fallback.
 */
sealed interface RenderedPreviewOutcome {
    /** a usable preview image URL out of the rendered page */
    data class Found(val url: String) : RenderedPreviewOutcome

    /** the page rendered, but exposed no usable image */
    data object NoImage : RenderedPreviewOutcome

    /** the rendered page never loaded / the scrape itself failed */
    data class Failed(val reason: String) : RenderedPreviewOutcome
}

/**
 * The tile's failure note when no preview could be healed — specific
 * per failure class, never one generic line. Pure — no I/O.
 *
 * [plainFailure] is why the plain fetch found nothing usable (HTTP
 * error, unreachable, no image in the HTML, same dead URL served);
 * [rendered] is the second method's outcome, null when it never ran.
 */
fun linkPreviewFailureNote(
    plainFailure: String,
    rendered: RenderedPreviewOutcome?,
): String = when (rendered) {
    is RenderedPreviewOutcome.Failed ->
        "Preview scrape failed: ${rendered.reason} (plain fetch: $plainFailure)"
    RenderedPreviewOutcome.NoImage ->
        "No preview image on the page, rendered either (plain fetch: $plainFailure)"
    is RenderedPreviewOutcome.Found ->
        "Page still serves the same preview image that failed to load"
    null -> plainFailure
}

/**
 * Decide what a re-scrape result means for an item. Pure — no I/O.
 *
 *   extractedUrl empty                    -> gate (page has no usable image)
 *   extractedUrl === failedUrl            -> gate (the page still serves the
 *                                            URL that just proved dead)
 *   extractedUrl === linkPreviewImageUrl  -> gate (writing it would be a
 *                                            no-op re-store of a dead URL)
 *   otherwise                             -> update (store the fresh URL)
 */
fun planLinkPreviewRefresh(
    item: MediaItem,
    extractedUrl: String = "",
    failedUrl: String = "",
    now: Long = System.currentTimeMillis(),
): LinkPreviewPlan {
    val fresh = extractedUrl.trim()
    val failed = failedUrl.trim()
    val stored = item.linkPreviewImageUrl.trim()
    val retryAt = now + LINK_PREVIEW_RETRY_MS
    if (fresh.isEmpty()) {
        return LinkPreviewPlan.Gate(retryAt, "no-image")
    }
    if ((failed.isNotEmpty() && fresh == failed) || (stored.isNotEmpty() && fresh == stored)) {
        return LinkPreviewPlan.Gate(retryAt, "same-as-stored")
    }
    return LinkPreviewPlan.Update(fresh)
}

/**
 * The save-time og-image extractor, ported from the extension's
 * `extractMetaImageFromHtml` (`background.js:482`) — the refresh runs the
 * SAME extractor, never a second parser.
 *
 * Pattern order: og:image:secure_url > og:image:url > og:image >
 * twitter:image:src > twitter:image > itemprop=image > link
 * rel=image_src, then the first meaningful `<img>` (data: and
 * sprite/icon/logo/avatar/emoji skipped). Relative URLs resolve against
 * the page's final URL.
 */
fun extractMetaImageFromHtml(html: String, baseUrl: String = ""): String {
    val patterns = listOf(
        Regex("""<meta[^>]+property=["']og:image:secure_url["'][^>]+content=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+property=["']og:image:url["'][^>]+content=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+name=["']twitter:image:src["'][^>]+content=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+name=["']twitter:image["'][^>]+content=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<meta[^>]+itemprop=["']image["'][^>]+content=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
        Regex("""<link[^>]+rel=["']image_src["'][^>]+href=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE),
    )
    for (pattern in patterns) {
        val raw = pattern.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (raw.isEmpty()) continue
        resolveAgainst(raw, baseUrl)?.let { return it }
    }

    // Fallback: first meaningful image from HTML
    val imgPattern = Regex("""<img[^>]+src=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
    val skip = Regex("sprite|icon|logo|avatar|emoji", RegexOption.IGNORE_CASE)
    for (match in imgPattern.findAll(html)) {
        val raw = match.groupValues.getOrNull(1)?.trim().orEmpty()
        if (raw.isEmpty()) continue
        if (raw.startsWith("data:")) continue
        if (skip.containsMatchIn(raw)) continue
        resolveAgainst(raw, baseUrl)?.let { return it }
    }
    return ""
}

/** resolve a possibly-relative URL against the page URL; null when unresolvable */
private fun resolveAgainst(raw: String, baseUrl: String): String? {
    if (raw.isBlank()) return null
    return try {
        if (baseUrl.isBlank()) {
            URL(raw).toString()
        } else {
            URL(URL(baseUrl), raw).toString()
        }
    } catch (_: Exception) {
        null
    }
}

/**
 * The favicon for a saved link — the extension's rule
 * (`saveLinkToImgVault`): `${origin}/favicon.ico`, derived, never
 * scraped. Empty when the URL does not parse.
 */
fun faviconUrlFor(url: String): String = runCatching {
    val parsed = URL(url)
    val port = if (parsed.port == -1) "" else ":${parsed.port}"
    "${parsed.protocol}://${parsed.host}$port/favicon.ico"
}.getOrDefault("")
