package com.imgvault.app.data.resolve

import com.imgvault.app.core.neon.asBooleanOrFalse
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asJsonValue
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.landingSeedHash
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.scene.sceneHostKey
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadKind
import com.imgvault.app.data.upload.hostKey
import com.imgvault.app.data.upload.hostSupportsKind
import com.imgvault.app.data.upload.uploadKindOf
import com.imgvault.app.data.upload.parseVaultBlobCopies
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Host-integrity / Resolve, pure half (parity #15).
 *
 * The extension splits this across Images / Videos / 3D tabs; Android
 * uses one tab per host because the phone screen is narrow and the
 * same item can then be judged once per host, scene parts included.
 * The safety rules are the extension's, with its known holes closed
 * and labelled in `android/AGENTS.md`:
 *
 * - a listing is complete or the check fails — this layer only ever
 *   receives a complete listing;
 * - trash, vault-blob, scene-part and multi-link references all
 *   protect a host file from the orphan list (the extension misses
 *   trash and several of these, which puts delete buttons on live
 *   files);
 * - TeraBox orphans are root-folder only and duplicate-aware
 *   (`packages/shared/teraboxRefs.js`): a same-name second copy with
 *   a different fs_id is an orphan, a name-only claim is a reference;
 * - unverified is its own bucket — a private Telegram channel, an
 *   over-20 MB Bot API gate hit, or a refused image probe is never
 *   reported as broken, and an unlistable host never reports
 *   "no orphans".
 */

enum class ResolveBucket(val label: String) {
    FOUND("Found"),
    BROKEN("Broken"),
    MISSING("Missing"),
    ORPHAN("Orphan"),
    UNVERIFIED("Unverified"),
    UNSUPPORTED("Unsupported"),
    DISMISSED("Dismissed"),
}

/** one file/post a host listing returned */
data class ResolveHostFile(
    val destination: UploadDestination,
    /** host file id (uDrop file_id, TeraBox fs_id, Filemoon filecode) */
    val id: String = "",
    /** short code when it differs from [id] (uDrop short_url) */
    val code: String = "",
    val name: String = "",
    val sizeBytes: Long? = null,
    val url: String = "",
    /** TeraBox exact path from the listing — deletes use this verbatim */
    val path: String = "",
    val folder: String = "",
    val messageId: Long = 0L,
    val thumbUrl: String = "",
    /** scene texture mates grouped under a model orphan */
    val textureFiles: List<ResolveHostFile> = emptyList(),
    val standaloneTexture: Boolean = false,
) {
    val hostKey: String get() = destination.hostKey
    val key: String
        get() = "$hostKey:${id.ifEmpty { code }.ifEmpty { path }.ifEmpty { messageId.toString() }}"
    val isSceneGroup: Boolean
        get() = textureFiles.isNotEmpty() || standaloneTexture || isSceneModelFileName(name)
    val displayName: String
        get() = name.ifBlank {
            if (messageId != 0L) "Telegram post $messageId" else id.ifBlank { code }
        }

    /** every key a DB reference may claim this file by */
    fun claimKeys(): Set<String> = buildSet {
        if (id.isNotEmpty()) add(id)
        if (code.isNotEmpty()) add(code)
        extractUdropCode(url)?.let { add(it) }
        extractFilemoonCode(url)?.let { add(it) }
        if (messageId != 0L) add(messageId.toString())
    }
}

/** one judged row on one host */
data class ResolveEntry(
    val destination: UploadDestination,
    val bucket: ResolveBucket,
    val item: MediaItem? = null,
    val file: ResolveHostFile? = null,
    val reason: String = "",
    /** stored codes/ids the verdict rests on, for the card's meta line */
    val codes: List<String> = emptyList(),
) {
    val hostKey: String get() = destination.hostKey
    val key: String
        get() = item?.let { "$hostKey:item:${it.id}" }
            ?: file?.let { "$hostKey:orphan:${it.key}" }
            ?: "$hostKey:entry:${reason.hashCode()}"
    val title: String
        get() = item?.title?.ifBlank { item.fileName }?.ifBlank { item.id }
            ?: file?.displayName
            ?: "Unknown"
}

/** one host's completed check */
data class ResolveHostResult(
    val destination: UploadDestination,
    val entries: List<ResolveEntry>,
    /** host files/posts the listing returned; null when unlistable */
    val listedCount: Int?,
    /** why orphans are unknown / scoped, empty when fully listable */
    val orphanNote: String = "",
    val checkedAtMs: Long = System.currentTimeMillis(),
    /** TeraBox files outside the root folder, never orphan candidates */
    val excludedNonRootCount: Int = 0,
) {
    val hostKey: String get() = destination.hostKey
    fun count(bucket: ResolveBucket): Int = entries.count { it.bucket == bucket }
    val foundCount: Int get() = count(ResolveBucket.FOUND)
    val brokenCount: Int get() = count(ResolveBucket.BROKEN)
    val missingCount: Int get() = count(ResolveBucket.MISSING)
    val orphanCount: Int get() = count(ResolveBucket.ORPHAN)
    val unverifiedCount: Int get() = count(ResolveBucket.UNVERIFIED)
    val unsupportedCount: Int get() = count(ResolveBucket.UNSUPPORTED)
    val dismissedCount: Int get() = count(ResolveBucket.DISMISSED)
    /** false when the host cannot be enumerated — orphan count is unknown, not zero */
    val orphansKnown: Boolean get() = listedCount != null
    val issueCount: Int
        get() = entries.count {
            it.bucket == ResolveBucket.BROKEN || it.bucket == ResolveBucket.MISSING ||
                it.bucket == ResolveBucket.ORPHAN || it.bucket == ResolveBucket.UNVERIFIED ||
                it.bucket == ResolveBucket.UNSUPPORTED
        }
}

/** a live probe verdict for hosts with no listing (ImgBB/Pixvid/Telegram file ids) */
enum class ResolveProbeStatus { FOUND, BROKEN, UNVERIFIED }

data class ResolveProbe(
    val status: ResolveProbeStatus,
    val reason: String,
)

/** an orphan-link candidate, ranked — never auto-linked */
data class ResolveCandidate(
    val item: MediaItem,
    val score: Int,
    val reason: String,
    val pending: Boolean,
    val alreadyStored: Boolean,
)

/** the Filemoon-style "this host will not take this file" flag */
data class HostUnsupportedFlag(
    val reason: String,
    val dismissed: Boolean,
)

/** host tab order on the Resolve screen */
val RESOLVE_HOST_ORDER: List<UploadDestination> = listOf(
    UploadDestination.TERABOX,
    UploadDestination.TELEGRAM,
    UploadDestination.FILEMOON,
    UploadDestination.UDROP,
    UploadDestination.PIXVID,
    UploadDestination.IMGBB,
)

private val SCENE_MODEL_EXTENSIONS = setOf(
    "spz", "glb", "gltf", "obj", "fbx", "stl", "3mf", "usdz", "usd", "blend", "dae", "ply",
    "abc", "bvh",
)
private val SCENE_TEXTURE_EXTENSIONS = setOf(
    "webp", "png", "jpg", "jpeg", "gif", "bmp", "tiff", "tga", "exr", "hdr",
)

fun isSceneModelFileName(name: String): Boolean =
    name.substringAfterLast('.', "").trim().lowercase() in SCENE_MODEL_EXTENSIONS

fun isSceneTextureFileName(name: String): Boolean =
    name.substringAfterLast('.', "").trim().lowercase() in SCENE_TEXTURE_EXTENSIONS

/** uDrop short code / file id out of a stored URL */
fun extractUdropCode(url: String): String? {
    if (url.isBlank()) return null
    return Regex("""udrop\.com(?:/file)?/([^/?#]+)""", RegexOption.IGNORE_CASE)
        .find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
}

/** Filemoon filecode out of a stored URL */
fun extractFilemoonCode(url: String): String? {
    if (url.isBlank()) return null
    return Regex("""filemoon\.sx/(?:d|e)/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
        .find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
}

/** TeraBox fs_id out of a dlink `?fid=<vuk>-<app>-<fs_id>` */
fun extractTeraBoxFsId(url: String): String {
    val fid = url.substringAfter("fid=", "").substringBefore("&").substringBefore("#")
    if (fid.isEmpty()) return ""
    val decoded = runCatching { java.net.URLDecoder.decode(fid, "UTF-8") }.getOrDefault(fid)
    val last = decoded.split("-").lastOrNull().orEmpty()
    return if (last.isNotEmpty() && last.all { it.isDigit() }) last else ""
}

private fun baseNameOfUrl(url: String): String {
    val clean = url.substringBefore('?').substringBefore('#')
    val base = clean.split('/').lastOrNull().orEmpty()
    return runCatching { java.net.URLDecoder.decode(base, "UTF-8") }.getOrDefault(base)
}

/** a reserved pending-upload row (extension `extraMetadata.pendingUpload`) */
fun isPendingUploadItem(item: MediaItem): Boolean {
    val raw = item.extra["pendingUpload"]
    return raw.asBooleanOrFalse() || raw.asTextOrEmpty().trim().lowercase() == "true"
}

fun pendingUploadFileName(item: MediaItem): String =
    item.extra["pendingUploadFileName"].asTextOrEmpty()

/** the host-unsupported flag for one host, or null when unflagged/malformed */
fun hostUnsupportedFlag(item: MediaItem, destination: UploadDestination): HostUnsupportedFlag? {
    val flag = item.extra["hostUnsupported"].asJsonObjectOrEmpty()[destination.hostKey]
        .asJsonObjectOrEmpty()
    val reason = flag["reason"].asTextOrEmpty().trim()
    if (reason.isEmpty()) return null
    val dismissedAt = flag["dismissedAt"].asTextOrEmpty().trim()
    return HostUnsupportedFlag(reason = reason, dismissed = dismissedAt.isNotEmpty())
}

/**
 * A copy of [extra] with one host's unsupported flag dismissed or
 * un-dismissed. The key is never deleted — the extension's mirror
 * lesson: a deleted extra key resurrects from the top-level mirror.
 */
fun withHostUnsupportedDismissed(
    extra: JsonObject,
    destination: UploadDestination,
    dismissed: Boolean,
    nowIso: String,
): JsonObject {
    val map = extra["hostUnsupported"].asJsonObjectOrEmpty().toMutableMap()
    val flag = map[destination.hostKey].asJsonObjectOrEmpty().toMutableMap()
    if (flag.isEmpty()) return extra
    if (dismissed) {
        flag["dismissedAt"] = JsonPrimitive(nowIso)
    } else {
        // clear only the dismissal stamp; the flag itself (reason
        // and all) stays, so the mirror cannot resurrect a dismissal
        flag.remove("dismissedAt")
    }
    map[destination.hostKey] = JsonObject(flag)
    val merged = extra.toMutableMap()
    merged["hostUnsupported"] = JsonObject(map)
    return JsonObject(merged)
}

/** extra_metadata alias keys per host — every mirror a copy writes */
fun hostAliasKeys(destination: UploadDestination): List<String> = when (destination) {
    UploadDestination.TERABOX -> listOf(
        "teraboxPath", "teraboxFsId", "teraboxDirectUrl", "teraboxWatchUrl",
        "teraboxUrl", "teraboxFileId", "teraboxFileName",
    )
    UploadDestination.TELEGRAM -> listOf(
        "telegramFileId", "telegramMessageId", "telegramWatchUrl",
        "telegramDirectUrl", "telegramUrl",
    )
    UploadDestination.IMGBB -> listOf("imgbbUrl", "imgbbDeleteUrl", "imgbbThumbUrl")
    UploadDestination.PIXVID -> listOf("pixvidUrl", "pixvidDeleteUrl", "pixvidThumbUrl")
    UploadDestination.FILEMOON -> listOf(
        "filemoonWatchUrl", "filemoonDirectUrl", "filemoonUrl", "filemoonFileId",
    )
    UploadDestination.UDROP -> listOf(
        "udropWatchUrl", "udropDirectUrl", "udropUrl", "udropFileId", "udropDeleteUrl",
    )
}

/**
 * A copy of [extra] with one host copy's references removed: nested
 * image/video host entry, top-level aliases, the `<host>Links`
 * multi-link list, and the sceneFiles entry for that host.
 * Encrypted vault-blob references are never touched — removing a
 * gallery copy must not orphan ciphertext.
 */
fun removeHostCopyExtra(
    extra: JsonObject,
    destination: UploadDestination,
    clearSceneTopLevelIds: Boolean = false,
): JsonObject {
    val key = destination.hostKey
    val merged = extra.toMutableMap()
    for (alias in hostAliasKeys(destination)) merged.remove(alias)
    merged.remove("${key}Links")
    for (bucket in listOf("imageHosts", "videoHosts")) {
        val hosts = merged[bucket].asJsonObjectOrEmpty().toMutableMap()
        if (hosts.remove(key) != null) {
            if (hosts.isEmpty()) merged.remove(bucket) else merged[bucket] = JsonObject(hosts)
        }
    }
    val sceneFiles = merged["sceneFiles"].asJsonObjectOrEmpty().toMutableMap()
    if (sceneFiles.isNotEmpty()) {
        val removed = sceneFiles.remove(key) != null
        val primary = sceneFiles["host"].asTextOrEmpty().trim().lowercase()
        if (primary == key) {
            val next = sceneFiles.keys.firstOrNull { it != "host" }
            if (next == null) sceneFiles.remove("host")
            else sceneFiles["host"] = JsonPrimitive(next)
        }
        val remainingHosts = sceneFiles.keys.filter { it != "host" }
        if (remainingHosts.isEmpty()) {
            merged.remove("sceneFiles")
        } else if (removed || primary == key) {
            merged["sceneFiles"] = JsonObject(sceneFiles)
        }
    }
    if (clearSceneTopLevelIds) {
        merged.remove("sceneSpzFileId")
        merged.remove("sceneTextureFileId")
    }
    return JsonObject(merged)
}

/** does this stored URL belong to [destination]? (scene pointer ownership) */
private fun urlBelongsToHost(url: String, destination: UploadDestination): Boolean {
    val lower = url.lowercase()
    return when (destination) {
        UploadDestination.TERABOX -> "terabox.com" in lower
        UploadDestination.TELEGRAM -> "t.me/" in lower || "telegram" in lower
        UploadDestination.UDROP -> "udrop.com" in lower
        UploadDestination.FILEMOON -> "filemoon.sx" in lower
        UploadDestination.IMGBB -> "ibb.co" in lower || "imgbb.com" in lower
        UploadDestination.PIXVID -> "pixvid.org" in lower
    }
}

/**
 * The item with one host copy blanked — the shape the missing-host
 * retry plans from when re-uploading a BROKEN copy, so the dead
 * destination is never picked as its own source and the
 * already-stored refusal does not fire. The DB row is untouched
 * until the replacement copy lands.
 */
fun withoutHostCopy(item: MediaItem, destination: UploadDestination): MediaItem {
    val scenePrimary = sceneHostKey(item) == destination.hostKey
    val cleaned = item.copy(
        pixvidUrl = if (destination == UploadDestination.PIXVID) "" else item.pixvidUrl,
        pixvidDeleteUrl = if (destination == UploadDestination.PIXVID) "" else item.pixvidDeleteUrl,
        imgbbUrl = if (destination == UploadDestination.IMGBB) "" else item.imgbbUrl,
        imgbbDeleteUrl = if (destination == UploadDestination.IMGBB) "" else item.imgbbDeleteUrl,
        imgbbThumbUrl = if (destination == UploadDestination.IMGBB) "" else item.imgbbThumbUrl,
        filemoonWatchUrl = if (destination == UploadDestination.FILEMOON) "" else item.filemoonWatchUrl,
        filemoonDirectUrl = if (destination == UploadDestination.FILEMOON) "" else item.filemoonDirectUrl,
        udropWatchUrl = if (destination == UploadDestination.UDROP) "" else item.udropWatchUrl,
        udropDirectUrl = if (destination == UploadDestination.UDROP) "" else item.udropDirectUrl,
        spzUrl = if (scenePrimary || urlBelongsToHost(item.spzUrl, destination)) "" else item.spzUrl,
        textureUrl = if (scenePrimary || urlBelongsToHost(item.textureUrl, destination)) {
            ""
        } else {
            item.textureUrl
        },
        extra = removeHostCopyExtra(item.extra, destination, clearSceneTopLevelIds = scenePrimary),
    )
    return cleaned
}

/** pending-upload flags cleared — the orphan-link recovery write */
fun withoutPendingUploadFlags(extra: JsonObject): JsonObject {
    val merged = extra.toMutableMap()
    merged.remove("pendingUpload")
    merged.remove("pendingUploadStartedAt")
    merged.remove("pendingUploadFileName")
    return JsonObject(merged)
}

// ---------------------------------------------------------------------------
// Reference collection
// ---------------------------------------------------------------------------

/** every way one item points at one host */
internal data class HostRefs(
    val codes: MutableSet<String> = linkedSetOf(),
    val ids: MutableSet<String> = linkedSetOf(),
    val messageIds: MutableSet<Long> = linkedSetOf(),
    val fileIds: MutableSet<String> = linkedSetOf(),
    val names: MutableSet<String> = linkedSetOf(),
    val urls: MutableSet<String> = linkedSetOf(),
    val path: String = "",
    val sceneSpzKeys: MutableSet<String> = linkedSetOf(),
    val sceneTextureKeys: MutableSet<String> = linkedSetOf(),
    val sceneSpzNames: MutableSet<String> = linkedSetOf(),
    val sceneTextureNames: MutableSet<String> = linkedSetOf(),
) {
    /** a primary reference exists (a bare filename alone is not one) */
    val hasPrimaryRef: Boolean
        get() = codes.isNotEmpty() || ids.isNotEmpty() || messageIds.isNotEmpty() ||
            fileIds.isNotEmpty() || path.isNotEmpty() || urls.isNotEmpty() ||
            sceneSpzKeys.isNotEmpty() || sceneTextureKeys.isNotEmpty()

    fun allClaimKeys(): Set<String> = buildSet {
        addAll(codes)
        addAll(ids)
        addAll(fileIds)
        addAll(sceneSpzKeys)
        addAll(sceneTextureKeys)
        messageIds.forEach { add(it.toString()) }
    }
}

private fun JsonObject.textOf(vararg keys: String): String {
    for (key in keys) {
        val value = this[key].asTextOrEmpty().trim()
        if (value.isNotEmpty()) return value
    }
    return ""
}

private fun extraObjects(extra: JsonObject, key: String): List<JsonObject> {
    val array = extra[key].asJsonValue() as? JsonArray ?: return emptyList()
    return array.mapNotNull { it as? JsonObject }
}

/** scene part refs for one host: (spz keys, texture keys, spz names, texture names) */
private fun scenePartRefs(
    item: MediaItem,
    destination: UploadDestination,
): List<Set<String>> {
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    val hostParts = sceneFiles[destination.hostKey].asJsonObjectOrEmpty()
    // legacy shape: sceneFiles.spz / sceneFiles.texture with no host
    // key — protect those ids on every scene host rather than guess
    val legacySpz = sceneFiles["spz"].asJsonObjectOrEmpty()
    val legacyTexture = sceneFiles["texture"].asJsonObjectOrEmpty()
    fun partKeys(part: JsonObject): Set<String> = buildSet {
        val fileId = part.textOf("fileId", "fs_id", "file_id")
        if (fileId.isNotEmpty()) add(fileId)
        val messageId = part.textOf("messageId")
        if (messageId.isNotEmpty()) add(messageId)
        val url = part.textOf("url", "watchUrl", "directUrl")
        extractUdropCode(url)?.let { add(it) }
        val fsId = extractTeraBoxFsId(url)
        if (fsId.isNotEmpty()) add(fsId)
    }
    fun partNames(part: JsonObject): Set<String> = buildSet {
        val name = part.textOf("filename", "fileName", "name")
        if (name.isNotEmpty()) add(name)
    }
    val spz = hostParts["spz"].asJsonObjectOrEmpty()
    val texture = hostParts["texture"].asJsonObjectOrEmpty()
    return listOf(
        partKeys(spz) + partKeys(legacySpz),
        partKeys(texture) + partKeys(legacyTexture),
        partNames(spz) + partNames(legacySpz),
        partNames(texture) + partNames(legacyTexture),
    )
}

/**
 * Collect one item's references to one host. [forJudging] excludes
 * vault-blob copies (a vaulted row is never judged as a gallery
 * copy); the orphan reference set includes them, plus trash rows,
 * so a live file never gets a delete button.
 */
internal fun collectHostRefs(
    item: MediaItem,
    destination: UploadDestination,
    forJudging: Boolean,
): HostRefs {
    val key = destination.hostKey
    val refs = HostRefs()
    val extra = item.extra

    fun addUrl(url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        refs.urls += clean
        when (destination) {
            UploadDestination.UDROP -> extractUdropCode(clean)?.let { refs.codes += it }
            UploadDestination.FILEMOON -> extractFilemoonCode(clean)?.let { refs.codes += it }
            UploadDestination.TERABOX -> {
                val fsId = extractTeraBoxFsId(clean)
                if (fsId.isNotEmpty()) refs.ids += fsId
                val base = baseNameOfUrl(clean)
                if (base.isNotEmpty()) refs.names += base
            }
            else -> Unit
        }
    }
    fun addLinkObject(link: JsonObject) {
        addUrl(link.textOf("url"))
        addUrl(link.textOf("watchUrl"))
        addUrl(link.textOf("directUrl"))
        addUrl(link.textOf("displayUrl"))
        val fileId = link.textOf("fileId", "fs_id", "file_id", "filecode")
        if (fileId.isNotEmpty()) {
            when (destination) {
                UploadDestination.TERABOX -> refs.ids += fileId
                UploadDestination.FILEMOON -> refs.codes += fileId
                UploadDestination.UDROP -> refs.ids += fileId
                UploadDestination.TELEGRAM -> refs.fileIds += fileId
                else -> refs.ids += fileId
            }
        }
        link.textOf("messageId").toLongOrNull()?.let { refs.messageIds += it }
        val filename = link.textOf("filename", "fileName")
        if (filename.isNotEmpty()) refs.names += filename
    }

    // nested host entries (image + video maps both — a copy can ride either)
    for (bucket in listOf("imageHosts", "videoHosts")) {
        val link = extra[bucket].asJsonObjectOrEmpty()[key].asJsonObjectOrEmpty()
        if (link.isNotEmpty()) addLinkObject(link)
    }
    // mapped host links (columns merged in by MediaItem)
    (item.imageHosts[key] ?: item.videoHosts[key])?.let { link ->
        addUrl(link.url)
        addUrl(link.displayUrl)
        addUrl(link.directUrl)
        if (link.fileId.isNotEmpty()) {
            when (destination) {
                UploadDestination.TERABOX, UploadDestination.UDROP -> refs.ids += link.fileId
                UploadDestination.FILEMOON -> refs.codes += link.fileId
                UploadDestination.TELEGRAM -> refs.fileIds += link.fileId
                else -> refs.ids += link.fileId
            }
        }
        link.messageId.toLongOrNull()?.let { refs.messageIds += it }
    }
    // multi-link lists (extension link-orphan appends here)
    for (entry in extraObjects(extra, "${key}Links")) addLinkObject(entry)
    // top-level aliases
    for (alias in hostAliasKeys(destination)) {
        val value = extra[alias].asTextOrEmpty().trim()
        if (value.isEmpty()) continue
        when {
            alias.endsWith("Url") || alias == "teraboxUrl" -> addUrl(value)
            alias == "teraboxPath" -> Unit // handled below
            alias == "teraboxFsId" || alias == "teraboxFileId" -> refs.ids += value
            alias == "telegramFileId" -> refs.fileIds += value
            alias == "telegramMessageId" -> value.toLongOrNull()?.let { refs.messageIds += it }
            alias == "filemoonFileId" -> refs.codes += value
            alias == "udropFileId" -> refs.ids += value
            alias == "teraboxFileName" -> refs.names += value
        }
    }
    // columns
    when (destination) {
        UploadDestination.PIXVID -> addUrl(item.pixvidUrl)
        UploadDestination.IMGBB -> addUrl(item.imgbbUrl)
        UploadDestination.FILEMOON -> {
            addUrl(item.filemoonWatchUrl)
            addUrl(item.filemoonDirectUrl)
        }
        UploadDestination.UDROP -> {
            addUrl(item.udropWatchUrl)
            addUrl(item.udropDirectUrl)
        }
        UploadDestination.TERABOX -> {
            if (item.teraboxFsId.isNotEmpty()) refs.ids += item.teraboxFsId
        }
        UploadDestination.TELEGRAM -> {
            item.telegramMessageIds.forEach { id ->
                id.toLongOrNull()?.let { refs.messageIds += it }
            }
        }
    }
    // scene parts + single-host pointers
    if (destination == UploadDestination.UDROP ||
        destination == UploadDestination.TERABOX ||
        destination == UploadDestination.TELEGRAM
    ) {
        val (spzKeys, textureKeys, spzNames, textureNames) = scenePartRefs(item, destination)
        refs.sceneSpzKeys += spzKeys
        refs.sceneTextureKeys += textureKeys
        refs.sceneSpzNames += spzNames
        refs.sceneTextureNames += textureNames
        refs.names += spzNames
        refs.names += textureNames
        if (urlBelongsToHost(item.spzUrl, destination)) {
            addUrl(item.spzUrl)
            extractUdropCode(item.spzUrl)?.let { refs.sceneSpzKeys += it }
            val fsId = extractTeraBoxFsId(item.spzUrl)
            if (fsId.isNotEmpty()) refs.sceneSpzKeys += fsId
            val base = baseNameOfUrl(item.spzUrl)
            if (base.isNotEmpty()) refs.sceneSpzNames += base
        }
        if (urlBelongsToHost(item.textureUrl, destination)) {
            addUrl(item.textureUrl)
            extractUdropCode(item.textureUrl)?.let { refs.sceneTextureKeys += it }
            val fsId = extractTeraBoxFsId(item.textureUrl)
            if (fsId.isNotEmpty()) refs.sceneTextureKeys += fsId
            val base = baseNameOfUrl(item.textureUrl)
            if (base.isNotEmpty()) refs.sceneTextureNames += base
        }
        // top-level scene ids belong to the primary scene host
        if (sceneHostKey(item) == key) {
            extra["sceneSpzFileId"].asTextOrEmpty().trim()
                .takeIf { it.isNotEmpty() }?.let { refs.sceneSpzKeys += it }
            extra["sceneTextureFileId"].asTextOrEmpty().trim()
                .takeIf { it.isNotEmpty() }?.let { refs.sceneTextureKeys += it }
        }
    }
    // vault blob copies — reference protection only, never judged
    if (!forJudging) {
        for (copy in parseVaultBlobCopies(extra)) {
            if (copy.host != key) continue
            addUrl(copy.encryptedBlobUrl)
            addUrl(copy.encryptedBlobWatchUrl)
            if (copy.encryptedBlobFileId.isNotEmpty()) {
                when (destination) {
                    UploadDestination.TERABOX, UploadDestination.UDROP ->
                        refs.ids += copy.encryptedBlobFileId
                    UploadDestination.TELEGRAM -> refs.fileIds += copy.encryptedBlobFileId
                    else -> refs.ids += copy.encryptedBlobFileId
                }
            }
            copy.encryptedBlobMessageId.toLongOrNull()?.let { refs.messageIds += it }
        }
        val vaultHost = extra["vaultHost"].asTextOrEmpty().trim().lowercase()
        if (vaultHost == key || vaultHost.isEmpty()) {
            addUrl(item.encryptedBlobUrl)
            if (item.encryptedBlobFileId.isNotEmpty()) {
                when (destination) {
                    UploadDestination.TERABOX, UploadDestination.UDROP ->
                        refs.ids += item.encryptedBlobFileId
                    UploadDestination.TELEGRAM -> refs.fileIds += item.encryptedBlobFileId
                    else -> Unit
                }
            }
            item.encryptedBlobMessageId.toLongOrNull()?.let { refs.messageIds += it }
        }
        if (item.encryptedFileName.isNotEmpty()) refs.names += item.encryptedFileName
    }
    // a pending reservation's filename protects its in-flight file
    val pendingName = pendingUploadFileName(item)
    if (pendingName.isNotEmpty()) refs.names += pendingName

    val path = if (destination == UploadDestination.TERABOX) item.teraboxPath else ""
    if (path.isNotEmpty()) {
        // the stored path's basename is a name-only claim: without it
        // a path-referenced file reads as an orphan
        val base = path.substringAfterLast('/')
        if (base.isNotEmpty()) refs.names += base
    }
    return refs.copy(path = path)
}

/** judged population: active, non-vault, non-system, non-pending rows */
internal fun isJudgedRow(item: MediaItem): Boolean {
    if (item.id.startsWith("__imgvault_")) return false
    if (item.extra["systemType"].asTextOrEmpty() == "secretVaultConfig") return false
    if (item.deletedAt.isNotEmpty()) return false
    if (item.isVaulted) return false
    if (isPendingUploadItem(item)) return false
    return true
}

private fun uploadKindOfItem(item: MediaItem): UploadKind = when (item.mediaKind) {
    "image" -> UploadKind.IMAGE
    "video" -> UploadKind.VIDEO
    "audio" -> UploadKind.AUDIO
    "scene" -> UploadKind.SCENE
    else -> UploadKind.OTHER
}

/** should a no-copy row of this kind count as Missing on this host? */
internal fun missingCountsFor(item: MediaItem, destination: UploadDestination): Boolean {
    if (item.mediaKind == "link") return false
    return hostSupportsKind(destination, uploadKindOfItem(item))
}

private fun sceneTextureExpected(item: MediaItem): Boolean {
    if (item.textureUrl.isNotEmpty() || (item.textureFileSize ?: 0L) > 0L) return true
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    return sceneFiles.values.any { value ->
        value.asJsonObjectOrEmpty()["texture"].asJsonObjectOrEmpty().isNotEmpty()
    } || item.extra["sceneTextureFileId"].asTextOrEmpty().isNotEmpty()
}

// ---------------------------------------------------------------------------
// Classifiers
// ---------------------------------------------------------------------------

/**
 * Classify one listable host (uDrop / Filemoon / TeraBox) from a
 * COMPLETE listing. [allItems] is every row (gallery + vault +
 * trash) for orphan protection; judging filters inside.
 */
fun classifyListedHost(
    destination: UploadDestination,
    allItems: List<MediaItem>,
    listed: List<ResolveHostFile>,
    orphanNote: String = "",
): ResolveHostResult {
    val label = hostLabel(destination.hostKey)
    val entries = mutableListOf<ResolveEntry>()
    val byClaimKey = linkedMapOf<String, ResolveHostFile>()
    val byName = linkedMapOf<String, ResolveHostFile>()
    for (file in listed) {
        for (claim in file.claimKeys()) byClaimKey.putIfAbsent(claim, file)
        if (file.name.isNotEmpty()) byName.putIfAbsent(file.name, file)
    }

    for (item in allItems) {
        if (!isJudgedRow(item)) continue
        val refs = collectHostRefs(item, destination, forJudging = true)
        val isScene = item.mediaKind == "scene"
        if (!refs.hasPrimaryRef) {
            if (!missingCountsFor(item, destination)) continue
            val flag = if (destination == UploadDestination.FILEMOON) {
                hostUnsupportedFlag(item, destination)
            } else {
                null
            }
            entries += when {
                flag != null && flag.dismissed -> ResolveEntry(
                    destination, ResolveBucket.DISMISSED, item = item,
                    reason = "$label rejected this file: ${flag.reason} (dismissed)",
                )
                flag != null -> ResolveEntry(
                    destination, ResolveBucket.UNSUPPORTED, item = item,
                    reason = "$label rejected this file: ${flag.reason}",
                )
                else -> ResolveEntry(
                    destination, ResolveBucket.MISSING, item = item,
                    reason = "No $label copy stored",
                )
            }
            continue
        }
        if (isScene && destination != UploadDestination.FILEMOON) {
            entries += classifySceneEntry(destination, item, refs, byClaimKey, byName)
            continue
        }
        val matched = when (destination) {
            UploadDestination.TERABOX -> {
                // fs_id is authoritative when stored: a same-name file
                // with a different fs_id is a duplicate, not this copy
                val byId = refs.ids.firstNotNullOfOrNull { byClaimKey[it] }
                byId ?: if (refs.ids.isEmpty()) {
                    refs.names.firstNotNullOfOrNull { byName[it] }
                        ?: refs.path.takeIf { it.isNotEmpty() }
                            ?.let { path -> listed.firstOrNull { it.path == path } }
                } else {
                    null
                }
            }
            else -> refs.allClaimKeys().firstNotNullOfOrNull { byClaimKey[it] }
        }
        val codes = refs.allClaimKeys().toList()
        entries += if (matched != null) {
            ResolveEntry(
                destination, ResolveBucket.FOUND, item = item, file = matched,
                reason = "Listed on $label as ${matched.displayName}" +
                    (sizeMismatchReason(item.fileSize, matched.sizeBytes)
                        ?.let { " · $it" } ?: ""),
                codes = codes,
            )
        } else {
            ResolveEntry(
                destination, ResolveBucket.BROKEN, item = item,
                reason = "Stored $label copy is not in the live $label listing" +
                    if (codes.isNotEmpty()) " (${codes.joinToString(", ")})" else "",
                codes = codes,
            )
        }
    }

    // orphans: listed files no row anywhere references
    val referencedKeys = linkedSetOf<String>()
    val teraboxIndex = TeraBoxRefIndex()
    for (item in allItems) {
        if (item.id.startsWith("__imgvault_")) continue
        val refs = collectHostRefs(item, destination, forJudging = false)
        referencedKeys += refs.allClaimKeys()
        if (destination == UploadDestination.TERABOX) {
            for (id in refs.ids) teraboxIndex.add(id, "")
            for (name in refs.names) {
                // pair the name with the item's ids when it has any,
                // so a same-name duplicate still reads as an orphan
                if (refs.ids.isEmpty()) teraboxIndex.add("", name)
                else for (id in refs.ids) teraboxIndex.add(id, name)
            }
            if (item.fileName.isNotEmpty() && refs.hasPrimaryRef) {
                if (refs.ids.isEmpty()) teraboxIndex.add("", item.fileName)
                else for (id in refs.ids) teraboxIndex.add(id, item.fileName)
            }
        }
    }
    var excludedNonRoot = 0
    val orphanFiles = listed.filter { file ->
        if (destination == UploadDestination.TERABOX && !isTeraBoxRootFile(file)) {
            excludedNonRoot++
            return@filter false
        }
        if (destination == UploadDestination.TERABOX) {
            !teraboxIndex.isReferenced(file.id, file.name)
        } else {
            file.claimKeys().none { it in referencedKeys }
        }
    }
    entries += orphanEntries(destination, orphanFiles)

    return ResolveHostResult(
        destination = destination,
        entries = sortResolveEntries(entries),
        listedCount = listed.size,
        orphanNote = orphanNote,
        excludedNonRootCount = excludedNonRoot,
    )
}

private fun classifySceneEntry(
    destination: UploadDestination,
    item: MediaItem,
    refs: HostRefs,
    byClaimKey: Map<String, ResolveHostFile>,
    byName: Map<String, ResolveHostFile>,
): ResolveEntry {
    val label = hostLabel(destination.hostKey)
    fun partMatched(keys: Set<String>, names: Set<String>): Boolean {
        if (keys.any { it in byClaimKey }) return true
        // name matching only when no id was stored for the part
        return keys.isEmpty() && names.any { it in byName }
    }
    val spzStored = refs.sceneSpzKeys.isNotEmpty() || refs.sceneSpzNames.isNotEmpty()
    val textureStored = refs.sceneTextureKeys.isNotEmpty() || refs.sceneTextureNames.isNotEmpty()
    val spzOk = spzStored && partMatched(refs.sceneSpzKeys, refs.sceneSpzNames)
    val textureOk = textureStored && partMatched(refs.sceneTextureKeys, refs.sceneTextureNames)
    val textureExpected = sceneTextureExpected(item)
    val codes = (refs.sceneSpzKeys + refs.sceneTextureKeys).toList()
    return when {
        spzOk && (!textureExpected || textureOk) -> ResolveEntry(
            destination, ResolveBucket.FOUND, item = item,
            reason = "Scene parts listed on $label",
            codes = codes,
        )
        !spzStored && !textureStored -> ResolveEntry(
            destination, ResolveBucket.MISSING, item = item,
            reason = "No $label scene copy stored",
            codes = codes,
        )
        else -> {
            val missingParts = buildList {
                if (!spzOk) add(if (spzStored) "spz file is not in the listing" else "no spz copy stored")
                if (textureExpected && !textureOk) {
                    add(
                        if (textureStored) {
                            "texture file is not in the listing"
                        } else {
                            "no texture copy stored"
                        },
                    )
                }
            }
            ResolveEntry(
                destination, ResolveBucket.BROKEN, item = item,
                reason = "Scene copy on $label is incomplete: ${missingParts.joinToString("; ")}",
                codes = codes,
            )
        }
    }
}

/** orphan entries, scene model+texture grouped on uDrop/TeraBox */
internal fun orphanEntries(
    destination: UploadDestination,
    orphanFiles: List<ResolveHostFile>,
): List<ResolveEntry> {
    val label = hostLabel(destination.hostKey)
    if (destination != UploadDestination.UDROP && destination != UploadDestination.TERABOX) {
        return orphanFiles.map { file ->
            ResolveEntry(
                destination, ResolveBucket.ORPHAN, file = file,
                reason = "On $label but no gallery, vault, trash or scene row references it",
                codes = file.claimKeys().toList(),
            )
        }
    }
    val models = orphanFiles.filter { isSceneModelFileName(it.name) }
    val textures = orphanFiles.filter {
        !isSceneModelFileName(it.name) && isSceneTextureFileName(it.name)
    }
    val regular = orphanFiles.filter {
        !isSceneModelFileName(it.name) && !isSceneTextureFileName(it.name)
    }
    fun stemOf(name: String): String =
        name.substringAfterLast('/').substringBeforeLast('.').lowercase()
    fun coreOf(stem: String): String = stem.split('_').last().split('-').last()
    val usedTextures = linkedSetOf<String>()
    val entries = mutableListOf<ResolveEntry>()
    for (model in models) {
        val stem = stemOf(model.name)
        val core = coreOf(stem)
        val mates = textures.filter { texture ->
            if (texture.key in usedTextures) return@filter false
            val texStem = stemOf(texture.name)
            val texBase = texStem.removeSuffix("_texture").removeSuffix("-texture")
            val mate = texStem == stem || texStem == core || texBase == stem ||
                stem.endsWith("_$texStem") || stem.endsWith("-$texStem") ||
                texStem.endsWith("_$core")
            if (mate) usedTextures += texture.key
            mate
        }
        entries += ResolveEntry(
            destination, ResolveBucket.ORPHAN,
            file = model.copy(textureFiles = mates),
            reason = "Scene file on $label but no scene row references it" +
                if (mates.isNotEmpty()) " (with ${mates.size} texture file(s))" else "",
            codes = model.claimKeys().toList(),
        )
    }
    for (texture in textures) {
        if (texture.key in usedTextures) continue
        entries += ResolveEntry(
            destination, ResolveBucket.ORPHAN,
            file = texture.copy(standaloneTexture = true),
            reason = "Texture-shaped file on $label but no scene row references it",
            codes = texture.claimKeys().toList(),
        )
    }
    for (file in regular) {
        entries += ResolveEntry(
            destination, ResolveBucket.ORPHAN, file = file,
            reason = "On $label but no gallery, vault, trash or scene row references it",
            codes = file.claimKeys().toList(),
        )
    }
    return entries
}

/**
 * The size-mismatch flag (1.0.103): a gallery row whose listed
 * host file is a different size than the row claims is carrying
 * the wrong content identity for that copy — the copy exists
 * (FOUND), but it is not the file the row describes. Null when
 * either size is unknown or they agree; the classifier appends
 * this to the entry reason wherever the listing carries a size.
 */
fun sizeMismatchReason(rowFileSize: Long?, hostFileSize: Long?): String? {
    if (rowFileSize == null || hostFileSize == null) return null
    if (rowFileSize == hostFileSize) return null
    return "size mismatch: gallery row is $rowFileSize bytes, " +
        "host file is $hostFileSize bytes"
}

/** the gallery row an orphan becomes under "Add to gallery" */
data class OrphanGalleryPlan(
    val id: String,
    val title: String,
    val fileName: String,
    val mimeType: String,
    /** registry kind: image / video / audio / scene */
    val kind: String,
    val isVideo: Boolean,
    val sizeBytes: Long,
)

/** mime from a filename extension — the orphan listing's only type signal */
fun orphanMimeType(fileName: String): String =
    when (fileName.substringAfterLast('.', "").trim().lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "heic" -> "image/heic"
        "heif" -> "image/heif"
        "avif" -> "image/avif"
        "tif", "tiff" -> "image/tiff"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/x-msvideo"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "opus" -> "audio/opus"
        "ogg", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        else -> {
            val extension = fileName.substringAfterLast('.', "").trim().lowercase()
            if (extension in SCENE_MODEL_EXTENSIONS) {
                "model/$extension"
            } else {
                "application/octet-stream"
            }
        }
    }

/**
 * Plan the gallery row for one orphan (1.0.103 "Add to gallery"):
 * a deterministic id from the host + the file's own identity
 * (id / code / path / message id / url, hashed — re-adding the
 * same orphan targets the same row, never a duplicate), title
 * from the filename, kind/mime from the extension, size from the
 * listing. A Telegram orphan knows only its message id, so its
 * name is the post name and its kind defaults to image — the
 * listing carries nothing better, and the row still names the
 * exact post it came from. Nothing here deletes or moves the
 * host file; the row is created and then verified by the same
 * landing invariant as an upload.
 */
fun orphanGalleryPlan(file: ResolveHostFile): OrphanGalleryPlan {
    val identity = listOf(
        file.hostKey,
        file.id,
        file.code,
        file.path,
        if (file.messageId != 0L) file.messageId.toString() else "",
        file.url,
        file.name,
    ).joinToString("|")
    val id = "android-orphan-${file.hostKey}-${landingSeedHash(identity).take(16)}"
    val fileName = file.name.ifBlank { file.displayName }
    val title = fileName.substringBeforeLast('.', fileName).ifBlank { fileName }
    val kind = when (uploadKindOf("", fileName)) {
        UploadKind.VIDEO -> "video"
        UploadKind.AUDIO -> "audio"
        UploadKind.SCENE -> "scene"
        else -> "image"
    }
    return OrphanGalleryPlan(
        id = id,
        title = title,
        fileName = fileName,
        mimeType = orphanMimeType(fileName),
        kind = kind,
        isVideo = kind == "video",
        sizeBytes = file.sizeBytes ?: 0L,
    )
}

/** TeraBox root-folder rule — non-root files belong to another tool */
fun isTeraBoxRootFile(file: ResolveHostFile): Boolean {
    val folder = file.folder.trim()
    if (folder.isEmpty() || folder == "root" || folder == "/") return true
    val path = file.path.trim()
    return path.startsWith("/") && path.count { it == '/' } == 1
}

/**
 * The duplicate-aware TeraBox reference index
 * (`packages/shared/teraboxRefs.js`, ported): fs_id claimed ⇒
 * referenced; name claimed by name only ⇒ referenced; name claimed
 * with a different fs_id ⇒ duplicate ⇒ orphan.
 */
internal class TeraBoxRefIndex {
    private val ids = linkedSetOf<String>()
    private val names = linkedSetOf<String>()
    private val idsByName = linkedMapOf<String, MutableSet<String>>()

    fun add(id: String, name: String) {
        val cleanId = id.trim()
        val cleanName = name.trim()
        if (cleanId.isNotEmpty()) ids += cleanId
        if (cleanName.isEmpty()) return
        names += cleanName
        val set = idsByName.getOrPut(cleanName) { linkedSetOf() }
        if (cleanId.isNotEmpty()) set += cleanId
    }

    fun isReferenced(fsId: String, name: String): Boolean {
        val cleanId = fsId.trim()
        val cleanName = name.trim()
        if (cleanId.isNotEmpty() && cleanId in ids) return true
        if (cleanName.isEmpty() || cleanName !in names) return false
        val claimed = idsByName[cleanName].orEmpty()
        if (claimed.isEmpty()) return true
        if (cleanId.isEmpty()) return true
        return cleanId in claimed
    }
}

/**
 * Classify Telegram from the public-channel listing (null when the
 * channel is private and posts cannot be enumerated) plus per-item
 * probe verdicts the repository computed (message listing/post page
 * and Bot API getFile). Orphans exist only when [listedMessageIds]
 * is non-null — private means unknown, never "no orphans".
 */
fun classifyTelegram(
    allItems: List<MediaItem>,
    listedMessageIds: Set<Long>?,
    probesByItemId: Map<String, ResolveProbe>,
    orphanNote: String = "",
): ResolveHostResult {
    val destination = UploadDestination.TELEGRAM
    val entries = mutableListOf<ResolveEntry>()
    for (item in allItems) {
        if (!isJudgedRow(item)) continue
        val refs = collectHostRefs(item, destination, forJudging = true)
        if (!refs.hasPrimaryRef) {
            if (missingCountsFor(item, destination)) {
                entries += ResolveEntry(
                    destination, ResolveBucket.MISSING, item = item,
                    reason = "No Telegram copy stored",
                )
            }
            continue
        }
        val probe = probesByItemId[item.id]
        val codes = refs.allClaimKeys().toList()
        entries += when (probe?.status) {
            ResolveProbeStatus.FOUND -> ResolveEntry(
                destination, ResolveBucket.FOUND, item = item,
                reason = probe.reason, codes = codes,
            )
            ResolveProbeStatus.BROKEN -> ResolveEntry(
                destination, ResolveBucket.BROKEN, item = item,
                reason = probe.reason, codes = codes,
            )
            else -> ResolveEntry(
                destination, ResolveBucket.UNVERIFIED, item = item,
                reason = probe?.reason
                    ?: "Telegram copy could not be verified — not marked broken",
                codes = codes,
            )
        }
    }
    if (listedMessageIds != null) {
        val referenced = linkedSetOf<Long>()
        for (item in allItems) {
            if (item.id.startsWith("__imgvault_")) continue
            referenced += collectHostRefs(item, destination, forJudging = false).messageIds
        }
        val orphans = listedMessageIds
            .filter { it !in referenced }
            .sorted()
            .map { messageId ->
                ResolveHostFile(
                    destination = destination,
                    name = "Telegram post $messageId",
                    messageId = messageId,
                )
            }
        entries += orphanEntries(destination, orphans)
    }
    return ResolveHostResult(
        destination = destination,
        entries = sortResolveEntries(entries),
        listedCount = listedMessageIds?.size,
        orphanNote = orphanNote,
    )
}

/**
 * Classify an image host with no account listing (ImgBB / Pixvid)
 * from live URL probes. Orphans are unknown by construction — the
 * note says so, the bucket stays empty.
 */
fun classifyProbedImageHost(
    destination: UploadDestination,
    allItems: List<MediaItem>,
    probesByItemId: Map<String, ResolveProbe>,
): ResolveHostResult {
    val label = hostLabel(destination.hostKey)
    val entries = mutableListOf<ResolveEntry>()
    for (item in allItems) {
        if (!isJudgedRow(item)) continue
        val refs = collectHostRefs(item, destination, forJudging = true)
        if (!refs.hasPrimaryRef) {
            if (missingCountsFor(item, destination)) {
                entries += ResolveEntry(
                    destination, ResolveBucket.MISSING, item = item,
                    reason = "No $label copy stored",
                )
            }
            continue
        }
        val probe = probesByItemId[item.id]
        entries += when (probe?.status) {
            ResolveProbeStatus.FOUND -> ResolveEntry(
                destination, ResolveBucket.FOUND, item = item,
                reason = probe.reason, codes = refs.urls.toList(),
            )
            ResolveProbeStatus.BROKEN -> ResolveEntry(
                destination, ResolveBucket.BROKEN, item = item,
                reason = probe.reason, codes = refs.urls.toList(),
            )
            else -> ResolveEntry(
                destination, ResolveBucket.UNVERIFIED, item = item,
                reason = probe?.reason
                    ?: "The stored $label URL could not be verified — not marked broken",
                codes = refs.urls.toList(),
            )
        }
    }
    return ResolveHostResult(
        destination = destination,
        entries = sortResolveEntries(entries),
        listedCount = null,
        orphanNote = "$label has no account-listing API in the app or extension, " +
            "so orphan files on $label are unknown — an empty orphan list here " +
            "does not mean there are none. Stored URLs are checked live instead.",
    )
}

/** issues first, then missing, orphans, unverified, unsupported, found */
fun sortResolveEntries(entries: List<ResolveEntry>): List<ResolveEntry> {
    fun rank(bucket: ResolveBucket): Int = when (bucket) {
        ResolveBucket.BROKEN -> 0
        ResolveBucket.MISSING -> 1
        ResolveBucket.ORPHAN -> 2
        ResolveBucket.UNVERIFIED -> 3
        ResolveBucket.UNSUPPORTED -> 4
        ResolveBucket.DISMISSED -> 5
        ResolveBucket.FOUND -> 6
    }
    return entries.sortedWith(
        compareBy<ResolveEntry> { rank(it.bucket) }
            .thenBy { it.title.lowercase() },
    )
}

// ---------------------------------------------------------------------------
// Orphan-link candidates
// ---------------------------------------------------------------------------

private fun normalizeMatchText(value: String): String =
    value.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        .replace(Regex("\\s+"), " ")

private fun slugOf(value: String): String =
    Regex("""\[([^\]]+)]""").find(value)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

/** does this row already carry a copy on the host? */
fun resolveHostCopyStored(item: MediaItem, destination: UploadDestination): Boolean {
    if (item.mediaKind == "scene") {
        val parts = item.extra["sceneFiles"].asJsonObjectOrEmpty()[destination.hostKey]
            .asJsonObjectOrEmpty()
        if (parts.isNotEmpty()) return true
    }
    val link = item.imageHosts[destination.hostKey] ?: item.videoHosts[destination.hostKey]
    return link?.hasAnything == true
}

/**
 * Rank link candidates for one orphan. Pending-upload reservations
 * and exact filename/title matches float first; the user still
 * picks and confirms — nothing links on a guess. [query] filters
 * the picker search.
 */
fun rankResolveCandidates(
    orphan: ResolveHostFile,
    allItems: List<MediaItem>,
    query: String = "",
    limit: Int = 50,
): List<ResolveCandidate> {
    val destination = orphan.destination
    val orphanName = normalizeMatchText(orphan.name)
    val orphanSlug = slugOf(orphan.name)
    val cleanQuery = query.trim().lowercase()
    val candidates = mutableListOf<ResolveCandidate>()
    for (item in allItems) {
        if (item.deletedAt.isNotEmpty() || item.isVaulted) continue
        if (item.id.startsWith("__imgvault_")) continue
        if (item.mediaKind == "link") continue
        val kindOk = if (orphan.isSceneGroup) {
            item.mediaKind == "scene"
        } else {
            hostSupportsKind(destination, uploadKindOfItem(item))
        }
        if (!kindOk) continue
        if (cleanQuery.isNotEmpty()) {
            val haystack = "${item.title} ${item.fileName} ${item.id}".lowercase()
            if (cleanQuery !in haystack) continue
        }
        val pending = isPendingUploadItem(item)
        val pendingName = normalizeMatchText(pendingUploadFileName(item))
        val fileName = normalizeMatchText(item.fileName)
        val title = normalizeMatchText(item.pageTitle)
        var score = 0
        var reason = "Compatible ${item.mediaKind} item"
        fun consider(candidate: String, exactScore: Int, label: String) {
            if (candidate.isEmpty() || orphanName.isEmpty()) return
            when {
                candidate == orphanName -> {
                    if (exactScore > score) {
                        score = exactScore
                        reason = label
                    }
                }
                minOf(candidate.length, orphanName.length) >= 12 &&
                    (candidate.contains(orphanName) || orphanName.contains(candidate)) -> {
                    val partial = exactScore - 25
                    if (partial > score) {
                        score = partial
                        reason = "$label (partial match)"
                    }
                }
            }
        }
        consider(pendingName, 120, "Pending upload with this filename")
        consider(fileName, 100, "Filename matches")
        consider(title, 90, "Title matches")
        if (orphanSlug.isNotEmpty() &&
            (slugOf(item.pageTitle) == orphanSlug || slugOf(item.fileName) == orphanSlug)
        ) {
            if (score < 95) {
                score = 95
                reason = "Bracketed slug matches"
            }
        }
        if (orphan.sizeBytes != null && orphan.sizeBytes > 0 &&
            item.fileSize != null && item.fileSize == orphan.sizeBytes
        ) {
            score += 15
            reason = "$reason · size matches"
        }
        val alreadyStored = resolveHostCopyStored(item, destination)
        if (pending) score += 10
        if (!alreadyStored) score += 5
        candidates += ResolveCandidate(
            item = item,
            score = score,
            reason = reason,
            pending = pending,
            alreadyStored = alreadyStored,
        )
    }
    return candidates
        .sortedWith(
            compareByDescending<ResolveCandidate> { it.score }
                .thenByDescending { it.pending }
                .thenBy { it.item.title.lowercase() },
        )
        .take(limit)
}

/** the extra_metadata a dismiss/undismiss write carries (pure, tested) */
fun hostUnsupportedDismissedExtra(
    item: MediaItem,
    destination: UploadDestination,
    dismissed: Boolean,
    nowIso: String = java.time.Instant.now().toString(),
): JsonObject = withHostUnsupportedDismissed(item.extra, destination, dismissed, nowIso)
