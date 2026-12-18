package com.imgvault.app.data.download

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.upload.isTelegramPostPageUrl

/** A download response failed validation — HTML where file bytes were expected, or nothing at all. */
class DownloadValidationException(message: String) : Exception(message)

/**
 * Download-to-device, pure half — a port of the extension's
 * `packages/shared/downloadTargets.js` (`getDownloadTarget` /
 * `getDownloadFileName` / `isHtmlContentType`) and
 * `nextgen-extension/src/utils/downloads.js` (the HTML / empty checks).
 *
 * The file itself is streamed by [ItemDownloader] into MediaStore; this
 * file decides WHAT to fetch, WHAT to call it, and WHEN to refuse loudly.
 * The download always fetches the currently-playing/shown source — the
 * URL the detail pane is already showing — never a silent cross-host
 * fallback.
 */

/** HTML means we hit a provider download/watch PAGE, not file bytes. */
fun isHtmlContentType(contentType: String = ""): Boolean =
    contentType.lowercase().contains("text/html")

/**
 * The URL a download fetches for one host of one item: the file itself,
 * never a watch page. Images take url → displayUrl → directUrl; videos
 * take the direct file link first, then the watch/page URL — a t.me post
 * page is skipped in both passes, exactly like playback ([MediaItem.displayVideo]).
 * Returns "" when that host holds nothing downloadable.
 */
fun resolveDownloadUrl(item: MediaItem, sourceKey: String, isVideo: Boolean): String {
    val key = sourceKey.trim().lowercase()
    if (isVideo) {
        val link = item.videoHosts[key] ?: return ""
        val direct = link.directUrl
        if (direct.isNotEmpty() && !isTelegramPostPageUrl(direct)) return direct
        val url = link.url.ifEmpty { link.displayUrl }
        if (url.isNotEmpty() && !isTelegramPostPageUrl(url)) return url
        return ""
    }
    val link = item.imageHosts[key] ?: return ""
    return link.url.ifEmpty { link.displayUrl }.ifEmpty { link.directUrl }
}

/**
 * Refuse an HTML response before a byte is written — the URL served a
 * download page, not file bytes. Call with the response's content-type
 * as soon as the headers arrive, so a whole HTML page is never streamed.
 */
fun requireDownloadableContentType(contentType: String, sourceKey: String) {
    if (isHtmlContentType(contentType)) {
        throw DownloadValidationException(
            "the URL served an HTML download page, not file bytes — open the ${hostLabel(sourceKey)} page instead",
        )
    }
}

/** Refuse an empty response after the stream ends — nothing was saved. */
fun requireDownloadedBytes(bytesRead: Long, sourceKey: String) {
    if (bytesRead <= 0) {
        throw DownloadValidationException("${hostLabel(sourceKey)} returned an empty response")
    }
}

// URL-path extensions worth trusting for a saved filename; anything else
// (php, html, no extension — signed CDN paths) falls through to the
// response content-type, then the kind default.
private val KNOWN_URL_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "svg",
    "mp4", "webm", "mov", "m4v", "mkv", "avi", "ts",
    "m4a", "mp3", "wav", "opus", "ogg", "oga", "flac", "aac", "m4b", "weba", "aif", "aiff",
    "json", "spz", "bin", "zip", "pdf", "glb", "gltf",
)

private val CONTENT_TYPE_EXTENSIONS = mapOf(
    "image/jpeg" to "jpg",
    "image/png" to "png",
    "image/webp" to "webp",
    "image/gif" to "gif",
    "image/bmp" to "bmp",
    "image/avif" to "avif",
    "image/svg+xml" to "svg",
    "video/mp4" to "mp4",
    "video/webm" to "webm",
    "video/quicktime" to "mov",
    "video/x-msvideo" to "avi",
    "video/x-matroska" to "mkv",
    "audio/mp4" to "m4a",
    "audio/mpeg" to "mp3",
    "audio/ogg" to "ogg",
    "audio/opus" to "opus",
    "audio/wav" to "wav",
    "audio/x-wav" to "wav",
    "audio/flac" to "flac",
    "audio/aac" to "aac",
    "audio/webm" to "weba",
    "application/json" to "json",
    "application/zip" to "zip",
)

private val KIND_DEFAULT_EXTENSIONS = mapOf(
    "image" to "jpg",
    "video" to "mp4",
    "audio" to "m4a",
    "scene" to "spz",
    "link" to "url",
)

private val FORBIDDEN_FILENAME_CHARS = setOf('<', '>', ':', '"', '/', '\\', '|', '?', '*')

/**
 * Filename for a download: sanitized item title + an extension resolved
 * URL path -> response content-type -> kind default (first that yields one).
 * Keeps an extension the title already carries instead of doubling it.
 */
fun downloadFileName(item: MediaItem, url: String = "", contentType: String = ""): String {
    val base = sanitizeFileNameBase(downloadItemTitle(item))
    val kind = downloadKind(item)
    val typeKey = contentType.split(";")[0].trim().lowercase()
    // title already carries a known extension (e.g. "clip.mp4") -> keep it.
    val baseExtMatch = Regex("""\.([A-Za-z0-9]{2,5})$""").find(base)
    if (baseExtMatch != null && KNOWN_URL_EXTENSIONS.contains(baseExtMatch.groupValues[1].lowercase())) {
        return base
    }
    val ext = extensionFromUrl(url)
        .ifEmpty { CONTENT_TYPE_EXTENSIONS[typeKey].orEmpty() }
        .ifEmpty { KIND_DEFAULT_EXTENSIONS[kind].orEmpty() }
        .ifEmpty { "bin" }
    return "$base.$ext"
}

private fun downloadItemTitle(item: MediaItem): String {
    val title = item.pageTitle.trim().ifEmpty { item.fileName.trim() }
    return title.ifEmpty { "untitled" }
}

private fun downloadKind(item: MediaItem): String {
    val explicit = item.kind.trim().lowercase()
    if (explicit in KIND_DEFAULT_EXTENSIONS) return explicit
    return when {
        item.isVideo -> "video"
        item.isLink -> "link"
        else -> "image"
    }
}

private fun extensionFromUrl(url: String): String {
    if (url.isBlank()) return ""
    return try {
        val path = url.substringBefore('?').substringBefore('#')
        val match = Regex("""\.([A-Za-z0-9]{2,5})$""").find(path) ?: return ""
        val ext = match.groupValues[1].lowercase()
        if (KNOWN_URL_EXTENSIONS.contains(ext)) ext else ""
    } catch (_: Exception) {
        ""
    }
}

private fun sanitizeFileNameBase(value: String): String {
    // char-by-char: no regex char classes, so no raw control chars can ever
    // end up in the name (they silently truncated the JS file once).
    val cleaned = StringBuilder()
    for (ch in value) {
        val code = ch.code
        if (code < 32 || FORBIDDEN_FILENAME_CHARS.contains(ch)) {
            cleaned.append('-')
        } else {
            cleaned.append(ch)
        }
    }
    val collapsed = cleaned.toString().replace(Regex("-+"), "-")
    val trimmed = collapsed.trim(' ', '.', '-')
    return trimmed.take(120).ifEmpty { "download" }
}

/** where one bulk-download item fetches from, host named (parity #16) */
data class BulkDownloadTarget(val url: String, val sourceKey: String)

/**
 * Bulk download source pick: the user's preferred host for the
 * kind first (the detail screen's serving order), then the other
 * hosts that actually hold a downloadable file. The picked host
 * is NAMED in the result — a file served by another host is never
 * silently passed off as the preferred one. Null = nothing
 * downloadable stored (link items save a .url instead; the caller
 * handles those). A scene downloads its .spz; texture/config are
 * separate bundle parts and are NOT silently bundled in.
 */
fun bulkDownloadTarget(
    item: MediaItem,
    imageProvider: String,
    videoProvider: String,
): BulkDownloadTarget? {
    if (item.isLink) return null
    if (item.isScene) {
        return item.spzUrl.takeIf { it.isNotEmpty() }
            ?.let { BulkDownloadTarget(it, "scene file") }
    }
    if (item.isVideo || item.isAudio) {
        for (source in item.videoSources(videoProvider)) {
            val url = resolveDownloadUrl(item, source.sourceKey, isVideo = true)
            if (url.isNotEmpty()) return BulkDownloadTarget(url, source.sourceKey)
        }
        return null
    }
    val preferred = imageProvider.trim().lowercase()
    val order = listOf(preferred) + item.imageHosts.keys.filter { it != preferred }
    for (key in order) {
        val url = resolveDownloadUrl(item, key, isVideo = false)
        if (url.isNotEmpty()) return BulkDownloadTarget(url, key)
    }
    // a TeraBox-only image may hold its file only as a video-host direct link
    val teraboxDirect = item.videoHosts["terabox"]?.directUrl.orEmpty()
    if (teraboxDirect.isNotEmpty() && !isTelegramPostPageUrl(teraboxDirect)) {
        return BulkDownloadTarget(teraboxDirect, "terabox")
    }
    return null
}
