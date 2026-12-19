package com.imgvault.app.data.scene

import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.model.MediaItem
import java.security.MessageDigest
import kotlinx.serialization.json.Json

/**
 * 3D scene viewer, pure half (parity #2) — how a scene item's .spz
 * bytes are acquired, mirroring the extension's `getSceneDirectUrl`
 * (`nextgen-extension/src/background/background.js`):
 * - uDrop `/file/` links never go stale (302 to the bytes, token
 *   minted per request) — fetch the stored link as-is.
 * - TeraBox dlinks expire in 8h — mint a fresh one from the stored
 *   path / fs_id, never trust the stored dlink when a mint handle
 *   exists. The stored dlink is only the labelled last resort when
 *   no handle was ever saved, and its failure names the expiry.
 * - Telegram stores only the post page as spzUrl — the durable
 *   handle is the file id in `extra_metadata.sceneFiles`, read back
 *   through the Bot API `getFile` (20 MB cap).
 * Rendering itself is the shared `packages/scene-viewer` core,
 * bundled into assets; this file only decides WHAT to fetch.
 */
sealed interface SceneFetchPlan {
    /** fetch this URL as-is (uDrop /file/ link, or a plain direct link) */
    data class DirectUrl(val url: String, val hostLabel: String) : SceneFetchPlan

    /** mint a fresh TeraBox dlink from the stored path / fs_id first */
    data class TeraBoxFresh(val fsId: String, val path: String) : SceneFetchPlan

    /** read back through the Telegram Bot API getFile */
    data class TelegramFile(val fileId: String) : SceneFetchPlan

    /** nothing fetchable was stored — the reason is the UI text */
    data class Missing(val reason: String) : SceneFetchPlan
}

/** the host key a scene's spz lives on, from sceneFiles or the URL shape */
fun sceneHostKey(item: MediaItem): String {
    val stored = item.extra["sceneFiles"].asJsonObjectOrEmpty()["host"]
        .asTextOrEmpty().trim().lowercase()
    if (stored.isNotEmpty()) return stored
    val url = item.spzUrl.lowercase()
    return when {
        "terabox.com" in url -> "terabox"
        "t.me/" in url || "telegram" in url -> "telegram"
        "udrop" in url -> "udrop"
        else -> ""
    }
}

/**
 * fileId out of a platform-local `/telegram-media/<fileId>?mt=` url —
 * the shape extension/web scene rows store in spz_url (the web route
 * and the extension SW serve it same-origin; the app must resolve it
 * through the Bot API instead). Port of telegramApi.js
 * `telegramFileIdFromLocalUrl`.
 */
fun telegramFileIdFromLocalUrl(url: String): String {
    val match = Regex("^/telegram-media/([^/?#]+)").find(url.trim()) ?: return ""
    return runCatching {
        java.net.URLDecoder.decode(match.groupValues[1], "UTF-8")
    }.getOrDefault(match.groupValues[1])
}

/** true for the platform-local telegram path shape above */
fun isTelegramLocalUrl(url: String): Boolean =
    url.trim().startsWith("/telegram-media/")

/** only absolute http(s) links may ever be GETted as-is */
fun isFetchableHttpUrl(url: String): Boolean =
    url.startsWith("https://") || url.startsWith("http://")

/** the spz file id the host knows the scene by (sceneFiles → sceneSpzFileId → videoHosts) */
fun sceneSpzFileId(item: MediaItem, hostKey: String): String {
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    val fromSceneFiles = sceneFiles[hostKey].asJsonObjectOrEmpty()["spz"]
        .asJsonObjectOrEmpty()["fileId"].asTextOrEmpty()
    if (fromSceneFiles.isNotEmpty()) return fromSceneFiles
    val topLevel = item.extra["sceneSpzFileId"].asTextOrEmpty()
    if (topLevel.isNotEmpty()) return topLevel
    if (hostKey == "telegram") {
        val fromLocalUrl = telegramFileIdFromLocalUrl(item.spzUrl)
        if (fromLocalUrl.isNotEmpty()) return fromLocalUrl
    }
    return item.videoHosts[hostKey]?.fileId.orEmpty()
}

/**
 * One host's fetch plan, or null when that host holds nothing
 * fetchable. A stored link is only ever fetched as-is when it is an
 * absolute http(s) URL — relative platform-local paths
 * (`/telegram-media/<fileId>`, a bare `/file/<code>`) are handles to
 * resolve per host, never URLs to GET (the raw OkHttp scheme error
 * the user saw 2026-12-19).
 */
private fun scenePlanForHost(item: MediaItem, host: String): SceneFetchPlan? {
    val fileId = sceneSpzFileId(item, host)
    return when (host) {
        "terabox" -> {
            val path = item.teraboxPath
            when {
                fileId.isNotEmpty() || path.isNotEmpty() ->
                    SceneFetchPlan.TeraBoxFresh(fsId = fileId, path = path)
                isFetchableHttpUrl(item.spzUrl) ->
                    SceneFetchPlan.DirectUrl(item.spzUrl, "TeraBox")
                else -> null
            }
        }
        "telegram" ->
            if (fileId.isNotEmpty()) SceneFetchPlan.TelegramFile(fileId) else null
        "udrop" -> {
            val link = item.videoHosts["udrop"]
            val url = listOf(item.spzUrl, link?.directUrl.orEmpty(), link?.url.orEmpty())
                .firstOrNull { isFetchableHttpUrl(it) }
            url?.let { SceneFetchPlan.DirectUrl(it, "uDrop") }
        }
        else -> null
    }
}

/** decide how this scene's .spz bytes are fetched — see the file doc */
fun sceneFetchPlan(item: MediaItem): SceneFetchPlan {
    // A telegram-local spz_url IS the telegram copy, whatever
    // sceneFiles.host (the first landed copy) says — resolve its
    // file id through the Bot API, never GET the relative path.
    if (isTelegramLocalUrl(item.spzUrl)) {
        scenePlanForHost(item, "telegram")?.let { return it }
    }
    val host = sceneHostKey(item)
    scenePlanForHost(item, host)?.let { return it }
    // The named host holds nothing fetchable (relative stored link,
    // missing handle) — another landed copy in sceneFiles may.
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    for (other in listOf("telegram", "terabox", "udrop")) {
        if (other == host) continue
        if (sceneFiles[other].asJsonObjectOrEmpty().isEmpty()) continue
        scenePlanForHost(item, other)?.let { return it }
    }
    if (isFetchableHttpUrl(item.spzUrl) && host.isEmpty()) {
        return SceneFetchPlan.DirectUrl(item.spzUrl, "the stored link")
    }
    return SceneFetchPlan.Missing(
        when {
            host == "telegram" || isTelegramLocalUrl(item.spzUrl) ->
                "This scene lives on Telegram but no file id was stored for it — " +
                    "the post page alone cannot hand over the scene file. " +
                    "Open it from the extension."
            item.spzUrl.isNotEmpty() && !isFetchableHttpUrl(item.spzUrl) ->
                "This scene's stored link is a relative path, not a fetchable " +
                    "URL, and no host file id was stored to resolve it from. " +
                    "Open it from the extension."
            host == "terabox" ->
                "This scene has no TeraBox file id, path or link stored — " +
                    "there is nothing to fetch the scene file from."
            host == "udrop" ->
                "This scene has no uDrop link stored — there is nothing " +
                    "to fetch the scene file from."
            else ->
                "This scene has no scene-file link stored — there is " +
                    "nothing to fetch. Open it from the extension."
        },
    )
}

/**
 * The on-device cache file name for a scene — keyed by item id +
 * stored link + stored size, so a re-uploaded scene (new link or
 * size) never serves the old bytes. The extension caches by scene
 * id in IndexedDB; Android's native cache is the same idea with the
 * staleness guard the id alone lacks.
 */
fun sceneCacheFileName(item: MediaItem): String {
    val seed = "${item.id}|${item.spzUrl}|${item.spzFileSize ?: 0L}"
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(seed.toByteArray(Charsets.UTF_8))
    val hex = digest.joinToString("") { "%02x".format(it) }
    return "scene-${hex.take(32)}.spz"
}

/** HTML where splat bytes were expected — a stale/blocked URL served a page */
fun sceneBytesLookLikeHtml(head: ByteArray): Boolean {
    val text = head.decodeToString().trimStart()
    return text.startsWith("<!DOCTYPE", ignoreCase = true) ||
        text.startsWith("<html", ignoreCase = true) ||
        text.startsWith("<")
}

/**
 * Refuse bytes that are not the scene file, loudly and specifically:
 * too small, an HTML page, or a size that disagrees with the stored
 * spz size. Returns the failure reason, or null when the bytes pass.
 */
fun sceneBytesFailure(bytes: Long, head: ByteArray, expectedBytes: Long?): String? = when {
    bytes < 1024 ->
        "the scene file came back at only $bytes bytes — that is not a scene"
    sceneBytesLookLikeHtml(head) ->
        "the link served an HTML page, not the scene file — the stored " +
            "link is stale or blocked"
    expectedBytes != null && expectedBytes > 0 && bytes != expectedBytes ->
        "the scene file is $bytes bytes but the item stores " +
            "$expectedBytes — refusing to render the wrong file"
    else -> null
}

/** one cached scene file, for eviction maths */
data class SceneCacheEntry(val name: String, val bytes: Long, val modifiedAt: Long)

/**
 * Which cached scenes to evict so the cache fits [capBytes] —
 * oldest first, never the file that was just written ([keepName]).
 * A single scene bigger than the cap is kept (evicting the thing
 * the user just opened would be absurd); everything else goes.
 */
fun sceneCacheEvictions(
    entries: List<SceneCacheEntry>,
    capBytes: Long,
    keepName: String,
): List<String> {
    var total = entries.sumOf { it.bytes }
    if (total <= capBytes) return emptyList()
    val evict = mutableListOf<String>()
    for (entry in entries.sortedBy { it.modifiedAt }) {
        if (total <= capBytes) break
        if (entry.name == keepName) continue
        evict += entry.name
        total -= entry.bytes
    }
    return evict
}

/**
 * The render config to hand the viewer core: the stored config_json
 * when it parses, null when none was stored. An unparseable stored
 * config also yields null (the extension's policy) — but the caller
 * names it, because auto-fit framing is not the stored framing.
 */
fun sceneConfigJson(item: MediaItem): String? {
    val raw = item.configJson.trim()
    if (raw.isEmpty() || raw == "null") return null
    return runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.let { raw }
}

/** true when a config was stored but does not parse — named in the UI */
fun sceneConfigUnreadable(item: MediaItem): Boolean {
    val raw = item.configJson.trim()
    return raw.isNotEmpty() && raw != "null" && sceneConfigJson(item) == null
}
