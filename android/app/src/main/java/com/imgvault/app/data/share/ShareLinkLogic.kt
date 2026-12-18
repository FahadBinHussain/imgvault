package com.imgvault.app.data.share

import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.model.HostLink
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.ui.update.UpdateManifest
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Public share-link scopes the web viewer already understands. */
enum class ShareScope { ITEM, COLLECTION, FILTER }

data class ShareLinkRecord(
    val id: String,
    val imageId: String,
    val token: String,
    val url: String,
    val payload: JsonObject,
    val createdAt: String,
    val updatedAt: String,
) {
    val title: String get() = sharePayloadTitle(payload)
    val subtitle: String get() = sharePayloadSubtitle(payload)
    val previewUrls: List<String> get() = sharePayloadPreviewUrls(payload)
}

data class CreatedShareLink(
    val token: String,
    val url: String,
    val title: String,
    val refreshedExisting: Boolean,
)

val SHARE_FILTERS = setOf("all", "image", "video", "link")

/**
 * The web route silently normalizes an unknown filter to `all`.
 * Android must not copy that widening: asking to share Audio or
 * Scenes and silently publishing the whole gallery would be a
 * privacy bug, so those filters refuse loudly instead.
 */
fun requireShareFilter(raw: String): String {
    val filter = raw.trim().lowercase().ifEmpty { "all" }
    if (filter !in SHARE_FILTERS) {
        throw ImgVaultException(
            "Public share links support All, Images, Videos and Links — " +
                "\"$raw\" cannot be shared as a view yet. Nothing was published.",
        )
    }
    return filter
}

fun shareKey(scope: ShareScope, itemId: String = "", collectionId: String = "", filter: String = "all"): String =
    when (scope) {
        ShareScope.ITEM -> itemId.trim().also {
            require(it.isNotEmpty()) { "item id is required" }
        }
        ShareScope.COLLECTION -> "collection:${collectionId.trim()}:${requireShareFilter(filter)}"
        ShareScope.FILTER -> "filter:${requireShareFilter(filter)}"
    }

fun newShareToken(): String = UUID.randomUUID().toString().replace("-", "")

fun shareBaseUrl(manifestUrl: String = UpdateManifest.DEFAULT_URL): String =
    manifestUrl.removeSuffix("/api/app-release").trimEnd('/')

fun publicShareUrl(token: String, manifestUrl: String = UpdateManifest.DEFAULT_URL): String =
    "${shareBaseUrl(manifestUrl)}/share/$token"

/**
 * Resolve the NextAuth owner for share_links.
 *
 * The media tables are single-tenant and Android authenticates to
 * Neon directly, but share_links.user_id is a real FK. A sole user
 * is unambiguous. Zero users means the web account has never been
 * created; several users means Android cannot know which web
 * account owns this library, and guessing would mint a link that
 * works publicly but is invisible/unrevocable on web /links.
 */
fun resolveShareOwnerId(userIds: List<String>): String {
    val distinct = userIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return when (distinct.size) {
        1 -> distinct.single()
        0 -> throw ImgVaultException(
            "No web user exists in this database yet — sign in to the ImgVault web app once, " +
                "then create the share link again.",
        )
        else -> throw ImgVaultException(
            "This database has ${distinct.size} web users, so Android cannot tell which one owns " +
                "this library. Create and manage share links from the web app for this database.",
        )
    }
}

fun requireShareableItem(item: MediaItem) {
    if (item.id.startsWith("__imgvault_") ||
        item.extra["systemType"].asTextOrEmpty() == "secretVaultConfig"
    ) {
        throw ImgVaultException("That system item cannot be shared.")
    }
    if (item.isVaulted) {
        throw ImgVaultException("Vaulted items cannot be shared — move it out of the Secret Vault first.")
    }
    if (item.deletedAt.isNotEmpty()) {
        throw ImgVaultException("That item is in trash — restore it before creating a public share link.")
    }
}

private val SHARE_SECRET_KEYS = setOf(
    "ai",
    "deleteurl",
    "imgbbdeleteurl",
    "pixviddeleteurl",
    "messageid",
    "telegrammessageid",
    "fileid",
    "fs_id",
    "teraboxfsid",
    "encryptedmetadata",
    "encryptedbloburl",
    "encryptedblobfileid",
    "encryptedblobmessageid",
    "encryptedfilename",
    "encryptedmimetype",
    "secretvaultconfig",
)

/**
 * Remove capability/secret fields recursively. The web sanitizer
 * only strips image-host delete URLs; Android goes further because
 * the public viewer returns this whole JSON to anyone with the
 * token. A delete URL or host file/message id must never ride in
 * a public snapshot.
 */
fun sanitizeShareValue(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(
        value.entries
            .filter { (key, _) -> key.lowercase() !in SHARE_SECRET_KEYS }
            .associate { (key, child) -> key to sanitizeShareValue(child) },
    )
    is JsonArray -> JsonArray(value.map(::sanitizeShareValue))
    else -> value
}

fun sanitizeShareObject(value: JsonObject): JsonObject =
    sanitizeShareValue(value) as JsonObject

private fun hostLinkJson(link: HostLink, video: Boolean): JsonObject = buildJsonObject {
    if (video) {
        val watch = link.displayUrl.ifEmpty { link.url }
        if (watch.isNotEmpty()) put("watchUrl", watch)
        if (link.url.isNotEmpty() && link.url != watch) put("url", link.url)
    } else {
        if (link.url.isNotEmpty()) put("url", link.url)
        if (link.displayUrl.isNotEmpty()) put("displayUrl", link.displayUrl)
    }
    if (link.directUrl.isNotEmpty()) put("directUrl", link.directUrl)
    if (link.thumbnailUrl.isNotEmpty()) put("thumbnailUrl", link.thumbnailUrl)
}

private fun hostMapJson(links: Map<String, HostLink>, video: Boolean): JsonObject =
    JsonObject(
        links.mapValues { (_, link) -> hostLinkJson(link, video) }
            .filterValues { it.isNotEmpty() },
    )

/**
 * The frozen item snapshot, mirroring web `toClientMediaItem`
 * (extra spread under camelCase columns, host maps rebuilt) with
 * the stronger sanitization above.
 */
fun shareItemPayload(item: MediaItem): JsonObject {
    requireShareableItem(item)
    val extra = sanitizeShareObject(item.extra)
    val imageHosts = hostMapJson(item.imageHosts, video = false)
    val videoHosts = hostMapJson(item.videoHosts, video = true)
    return buildJsonObject {
        // extra first, columns overlay it — the web order
        extra.forEach { (key, value) -> put(key, value) }
        put("id", item.id)
        put("kind", item.kind.ifEmpty { item.mediaKind })
        put("isVideo", item.isVideo)
        put("isLink", item.isLink)
        put("pageTitle", item.pageTitle)
        put("description", item.description)
        put("tags", JsonArray(item.tags.map { JsonPrimitive(it) }))
        if (item.collectionId.isNullOrBlank()) put("collectionId", JsonNull) else put("collectionId", item.collectionId)
        put("internalAddedTimestamp", item.internalAddedTimestamp)
        put("sourceImageUrl", item.sourceImageUrl)
        put("sourcePageUrl", item.sourcePageUrl)
        put("fileName", item.fileName)
        item.fileSize?.let { put("fileSize", it) } ?: put("fileSize", JsonNull)
        item.width?.let { put("width", it) } ?: put("width", JsonNull)
        item.height?.let { put("height", it) } ?: put("height", JsonNull)
        item.duration.toDoubleOrNull()?.let { put("duration", it) } ?: put("duration", JsonNull)
        put("fileType", item.fileType)
        put("fileTypeSource", item.fileTypeSource)
        put("creationDate", item.creationDate)
        put("creationDateSource", item.creationDateSource)
        put("sha256", item.sha256)
        put("pHash", item.pHash)
        put("aHash", item.aHash)
        put("dHash", item.dHash)
        put("exifMetadata", sanitizeShareObject(item.exif))
        put("pixvidUrl", item.pixvidUrl)
        put("imgbbUrl", item.imgbbUrl)
        put("imgbbThumbUrl", item.imgbbThumbUrl)
        put("filemoonWatchUrl", item.filemoonWatchUrl)
        put("filemoonDirectUrl", item.filemoonDirectUrl)
        put("udropWatchUrl", item.udropWatchUrl)
        put("udropDirectUrl", item.udropDirectUrl)
        put("linkUrl", item.linkUrl)
        put("linkUrlCanonical", item.linkUrlCanonical)
        put("linkPreviewImageUrl", item.linkPreviewImageUrl)
        put("faviconUrl", item.faviconUrl)
        put("lastVisitedAt", item.lastVisitedAt)
        put("spzUrl", item.spzUrl)
        item.spzFileSize?.let { put("spzFileSize", it) } ?: put("spzFileSize", JsonNull)
        put("textureUrl", item.textureUrl)
        item.textureFileSize?.let { put("textureFileSize", it) } ?: put("textureFileSize", JsonNull)
        put("configJson", item.configJson)
        if (item.deletedAt.isEmpty()) put("deletedAt", JsonNull) else put("deletedAt", item.deletedAt)
        put("createdAt", item.createdAt)
        put("updatedAt", item.updatedAt)
        put("extraMetadata", extra)
        put("imageHosts", imageHosts)
        put("videoHosts", videoHosts)
        put("isVaulted", false)
        put("vaultMode", "")
        put("vaultedAt", "")
        put("filemoonUrl", item.videoHosts["filemoon"]?.displayUrl.orEmpty()
            .ifEmpty { item.videoHosts["filemoon"]?.url.orEmpty() }
            .ifEmpty { item.filemoonWatchUrl })
        put("udropUrl", item.videoHosts["udrop"]?.displayUrl.orEmpty()
            .ifEmpty { item.videoHosts["udrop"]?.url.orEmpty() }
            .ifEmpty { item.udropWatchUrl })
        put("teraboxUrl", item.videoHosts["terabox"]?.displayUrl.orEmpty()
            .ifEmpty { item.videoHosts["terabox"]?.url.orEmpty() })
        put("_isSummary", false)
    }
}

fun shareAlbumPayload(
    scope: ShareScope,
    filter: String,
    collectionId: String?,
    collectionName: String?,
    items: List<MediaItem>,
): JsonObject {
    require(scope != ShareScope.ITEM) { "album payload needs collection/filter scope" }
    val cleanFilter = requireShareFilter(filter)
    val visible = items.filter {
        it.deletedAt.isEmpty() && !it.isVaulted &&
            !it.id.startsWith("__imgvault_") &&
            it.extra["systemType"].asTextOrEmpty() != "secretVaultConfig"
    }.filter { cleanFilter == "all" || it.mediaKind == cleanFilter }
    if (visible.isEmpty()) {
        throw ImgVaultException("No shareable items found for this view — nothing was published.")
    }
    val title = when {
        scope == ShareScope.COLLECTION -> collectionName?.trim().orEmpty().ifEmpty { "Shared album" }
        cleanFilter == "image" -> "Shared images"
        cleanFilter == "video" -> "Shared videos"
        cleanFilter == "link" -> "Shared links"
        else -> "Shared gallery"
    }
    return buildJsonObject {
        put("shareVersion", 1)
        put("shareType", "album")
        put("scope", if (scope == ShareScope.COLLECTION) "collection" else "filter")
        put("filter", cleanFilter)
        put("title", title)
        if (scope == ShareScope.COLLECTION && !collectionId.isNullOrBlank()) {
            put("collectionId", collectionId)
        } else {
            put("collectionId", JsonNull)
        }
        put("itemCount", visible.size)
        put("items", JsonArray(visible.map(::shareItemPayload)))
    }
}

fun sharePayloadItems(payload: JsonObject): List<JsonObject> {
    val items = payload["items"] as? JsonArray
    if (payload["shareType"].asTextOrEmpty() == "album" && items != null) {
        return items.map { it.asJsonObjectOrEmpty() }.filter { it.isNotEmpty() }
    }
    return if (payload.isEmpty()) emptyList() else listOf(payload)
}

fun sharePayloadTitle(payload: JsonObject): String {
    if (payload["shareType"].asTextOrEmpty() == "album") {
        return payload["title"].asTextOrEmpty().ifEmpty { "Shared album" }
    }
    return payload["pageTitle"].asTextOrEmpty()
        .ifEmpty { payload["fileName"].asTextOrEmpty() }
        .ifEmpty { payload["linkUrl"].asTextOrEmpty() }
        .ifEmpty { "Untitled" }
}

fun sharePayloadSubtitle(payload: JsonObject): String {
    if (payload["shareType"].asTextOrEmpty() != "album") return "Single item"
    val items = sharePayloadItems(payload)
    val images = items.count { sharePayloadKind(it) == "image" }
    val videos = items.count { sharePayloadKind(it) == "video" }
    val links = items.count { sharePayloadKind(it) == "link" }
    return "${items.size} items · $images images · $videos videos · $links links"
}

private fun sharePayloadKind(item: JsonObject): String {
    val kind = item["kind"].asTextOrEmpty().lowercase()
    return when {
        item["isLink"].asTextOrEmpty() in setOf("true", "t", "1") || item["linkUrl"].asTextOrEmpty().isNotEmpty() -> "link"
        kind in setOf("image", "video", "link", "audio", "scene") -> kind
        item["isVideo"].asTextOrEmpty() in setOf("true", "t", "1") -> "video"
        else -> "image"
    }
}

fun sharePayloadPreviewUrls(payload: JsonObject): List<String> =
    sharePayloadItems(payload).take(4).map { item ->
        val imageHosts = item["imageHosts"].asJsonObjectOrEmpty()
        val imgbb = imageHosts["imgbb"].asJsonObjectOrEmpty()
        val pixvid = imageHosts["pixvid"].asJsonObjectOrEmpty()
        listOf(
            item["linkPreviewImageUrl"].asTextOrEmpty(),
            imgbb["thumbnailUrl"].asTextOrEmpty(),
            imgbb["url"].asTextOrEmpty(),
            pixvid["thumbnailUrl"].asTextOrEmpty(),
            pixvid["url"].asTextOrEmpty(),
            item["imgbbThumbUrl"].asTextOrEmpty(),
            item["imgbbUrl"].asTextOrEmpty(),
            item["pixvidUrl"].asTextOrEmpty(),
            item["textureUrl"].asTextOrEmpty(),
            item["sourceImageUrl"].asTextOrEmpty(),
        ).firstOrNull { it.startsWith("http://") || it.startsWith("https://") }.orEmpty()
    }.filter { it.isNotEmpty() }
