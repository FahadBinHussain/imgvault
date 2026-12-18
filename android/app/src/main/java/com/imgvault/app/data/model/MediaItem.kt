package com.imgvault.app.data.model

import com.imgvault.app.core.neon.asBooleanOrFalse
import com.imgvault.app.core.neon.asJsonListOrEmpty
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asLongOrNull
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.upload.AUDIO_EXTENSIONS
import com.imgvault.app.data.upload.ProviderCatalog
import com.imgvault.app.data.upload.isTelegramPostPageUrl
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * One media item, mapped from a `public.media_items` row.
 *
 * The mapping mirrors the extension's `fromNeonMediaRow` (snake_case columns
 * -> camelCase fields, `extra_metadata` spread over the item). The vault
 * fields live INSIDE `extra_metadata`, so they are read from there — the same
 * place the extension reads them from.
 *
 * `@Serializable` (1.0.48): the local gallery cache stores the whole row as
 * one JSON blob, so a field added here is cached automatically — no mapper
 * column to forget. Only constructor properties are serialized; the computed
 * `val`s (imageHosts, teraboxFsId, …) are derived on read.
 */
@Serializable
data class MediaItem(
    val id: String = "",
    val kind: String = "",
    val isVideo: Boolean = false,
    val isLink: Boolean = false,
    val pageTitle: String = "",
    val description: String = "",
    val tags: List<String> = emptyList(),
    val collectionId: String? = null,
    val internalAddedTimestamp: String = "",
    val sourceImageUrl: String = "",
    val sourcePageUrl: String = "",
    val fileName: String = "",
    val fileSize: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val duration: String = "",
    val fileType: String = "",
    val creationDate: String = "",
    val sha256: String = "",
    val pHash: String = "",
    val aHash: String = "",
    val dHash: String = "",
    val pixvidUrl: String = "",
    val pixvidDeleteUrl: String = "",
    val imgbbUrl: String = "",
    val imgbbDeleteUrl: String = "",
    val imgbbThumbUrl: String = "",
    val filemoonWatchUrl: String = "",
    val filemoonDirectUrl: String = "",
    val udropWatchUrl: String = "",
    val udropDirectUrl: String = "",
    val linkUrl: String = "",
    val linkUrlCanonical: String = "",
    val linkPreviewImageUrl: String = "",
    val faviconUrl: String = "",
    val spzUrl: String = "",
    val deletedAt: String = "",
    // 1.0.67: the detail screen shows the extension's full field set
    // (`packages/shared/mediaFieldRegistry.js`); the queries always
    // selected these columns, the mapper just dropped them. Defaults
    // keep old cache blobs decoding (missing keys fill defaults).
    val fileTypeSource: String = "",
    val creationDateSource: String = "",
    val lastVisitedAt: String = "",
    val spzFileSize: Long? = null,
    val textureUrl: String = "",
    val textureFileSize: Long? = null,
    val configJson: String = "",
    val createdAt: String = "",
    val updatedAt: String = "",
    /**
     * The `exif_metadata` column (parity #38) — only the detail load
     * selects it, so gallery/cache items carry the empty object and
     * the detail screen (which always loads its row fresh) shows the
     * real entries. Default keeps old cache blobs decoding.
     */
    val exif: JsonObject = JsonObject(emptyMap()),
    val extra: JsonObject = JsonObject(emptyMap()),
) {
    /** the image hosts the item actually has links for */
    val imageHosts: Map<String, HostLink>
        get() {
            val fromExtra = extra["imageHosts"].asJsonObjectOrEmpty()
            val map = linkedMapOf<String, HostLink>()
            // the host SET comes from the catalog ([ProviderCatalog]);
            // only the column mapping below is DB shape. A catalog
            // host with no column mapping here is skipped — it has no
            // top-level columns to read, and its nested entry (below)
            // is still picked up.
            for (service in ProviderCatalog.IMAGE_UPLOAD_SERVICES) {
                when (service.key) {
                    "pixvid" -> map["pixvid"] = HostLink(
                        url = pixvidUrl,
                        thumbnailUrl = extra["pixvidThumbUrl"].asTextOrEmpty(),
                    )
                    "imgbb" -> map["imgbb"] = HostLink(
                        url = imgbbUrl,
                        thumbnailUrl = imgbbThumbUrl,
                    )
                }
            }
            fromExtra.forEach { (key, value) ->
                val link = value.asJsonObjectOrEmpty()
                val existing = map[key]
                map[key] = HostLink(
                    url = link["url"].asTextOrEmpty().ifEmpty { existing?.url.orEmpty() },
                    displayUrl = link["displayUrl"].asTextOrEmpty(),
                    directUrl = link["directUrl"].asTextOrEmpty(),
                    deleteUrl = link["deleteUrl"].asTextOrEmpty(),
                    messageId = link["messageId"].asTextOrEmpty(),
                    thumbnailUrl = link["thumbnailUrl"].asTextOrEmpty()
                        .ifEmpty { link["thumbUrl"].asTextOrEmpty() }
                        .ifEmpty { existing?.thumbnailUrl.orEmpty() },
                    fileId = link["fileId"].asTextOrEmpty()
                        .ifEmpty { link["fs_id"].asTextOrEmpty() }
                        .ifEmpty { existing?.fileId.orEmpty() },
                )
            }
            return map.filterValues { it.hasAnything }
        }

    /** the video hosts the item actually has links for */
    val videoHosts: Map<String, HostLink>
        get() {
            val fromExtra = extra["videoHosts"].asJsonObjectOrEmpty()
            val map = linkedMapOf<String, HostLink>()
            // same catalog rule as [imageHosts]: the host set is the
            // catalog's video list, the column mapping is DB shape.
            for (service in ProviderCatalog.VIDEO_UPLOAD_SERVICES) {
                when (service.key) {
                    "filemoon" -> map["filemoon"] = HostLink(
                        url = filemoonWatchUrl,
                        directUrl = filemoonDirectUrl,
                    )
                    "udrop" -> map["udrop"] = HostLink(
                        url = udropWatchUrl,
                        directUrl = udropDirectUrl,
                    )
                    // terabox keeps its links on the item itself, not on a host column
                    "terabox" -> map["terabox"] = HostLink(
                        url = extra["teraboxUrl"].asTextOrEmpty(),
                        displayUrl = extra["teraboxWatchUrl"].asTextOrEmpty(),
                        directUrl = extra["teraboxDirectUrl"].asTextOrEmpty(),
                    )
                }
            }
            fromExtra.forEach { (key, value) ->
                val link = value.asJsonObjectOrEmpty()
                val existing = map[key]
                map[key] = HostLink(
                    // a video host names its page "watchUrl"
                    url = link["url"].asTextOrEmpty()
                        .ifEmpty { link["watchUrl"].asTextOrEmpty() }
                        .ifEmpty { existing?.url.orEmpty() },
                    displayUrl = link["displayUrl"].asTextOrEmpty()
                        .ifEmpty { link["watchUrl"].asTextOrEmpty() },
                    directUrl = link["directUrl"].asTextOrEmpty()
                        .ifEmpty { existing?.directUrl.orEmpty() },
                    deleteUrl = link["deleteUrl"].asTextOrEmpty(),
                    messageId = link["messageId"].asTextOrEmpty(),
                    thumbnailUrl = link["thumbnailUrl"].asTextOrEmpty(),
                    fileId = link["fileId"].asTextOrEmpty()
                        .ifEmpty { link["fs_id"].asTextOrEmpty() }
                        .ifEmpty { existing?.fileId.orEmpty() },
                )
            }
            return map.filterValues { it.hasAnything }
        }

    /**
     * The image to DISPLAY.
     *
     * Playable-first like the extension (2.19.16): the preferred host is
     * tried first, and only when it has no link does the host that actually
     * holds the file answer — with its name, so the UI can say which host is
     * serving the picture instead of silently showing another host's file.
     */
    fun displayImage(preferredProvider: String): HostLink? {
        val links = imageHosts
        if (links.isEmpty()) return null
        val preferred = preferredProvider.trim().lowercase()
        val order = listOf(preferred) + links.keys.filter { it != preferred }
        for (key in order) {
            val link = links[key] ?: continue
            val url = link.url.ifEmpty { link.displayUrl }.ifEmpty { link.directUrl }
            if (url.isNotEmpty()) return link.copy(url = url, sourceKey = key)
        }
        return null
    }

    /**
     * The video hosts the item actually has a PLAYABLE link on, preferred
     * host first — the same order [displayVideo] plays in. A direct file
     * link wins over a watch page (a watch page is HTML, the player
     * cannot read it), and a t.me post page is skipped in both passes:
     * a private Telegram channel stores its post page as the direct link,
     * and feeding it to the player mounts an HTML page.
     */
    fun videoSources(preferredProvider: String): List<HostLink> {
        val links = videoHosts
        if (links.isEmpty()) return emptyList()
        val preferred = preferredProvider.trim().lowercase()
        val order = listOf(preferred) + links.keys.filter { it != preferred }
        val playable = mutableListOf<HostLink>()
        val seen = mutableSetOf<String>()
        for (key in order) {
            val link = links[key] ?: continue
            val direct = link.directUrl
            if (direct.isNotEmpty() && !isTelegramPostPageUrl(direct)) {
                playable += link.copy(url = direct, sourceKey = key)
                seen += key
            }
        }
        for (key in order) {
            if (key in seen) continue
            val link = links[key] ?: continue
            val url = link.url.ifEmpty { link.displayUrl }
            if (url.isNotEmpty() && !isTelegramPostPageUrl(url)) {
                playable += link.copy(url = url, sourceKey = key)
            }
        }
        return playable
    }

    /**
     * The video to PLAY — a direct file link wins, because a watch page is an
     * html page and the player cannot read it.
     */
    fun displayVideo(preferredProvider: String): HostLink? =
        videoSources(preferredProvider).firstOrNull()

    /** the thumbnail to show in the grid (falls back to the full image) */
    fun thumbnail(preferredProvider: String): String {
        val links = imageHosts
        val preferred = preferredProvider.trim().lowercase()
        val order = listOf(preferred) + links.keys.filter { it != preferred }
        for (key in order) {
            val link = links[key] ?: continue
            val thumb = link.thumbnailUrl
            if (thumb.isNotEmpty()) return thumb
        }
        return displayImage(preferredProvider)?.url.orEmpty()
    }

    /**
     * The preview image for a link item — the extension's chain
     * (`nextgen-extension/src/utils/linkPreview.js` `pickLinkPreviewImage`):
     * linkPreviewImageUrl → previewImageUrl → ogImage → thumbnailUrl.
     * The favicon is deliberately NOT in the chain: a 16px favicon
     * stretched over a full card renders as a blurry smear. The last
     * three come from `extra_metadata` — the extension's `fromNeonMediaRow`
     * spreads every extra key top-level, so they live there, not in columns.
     */
    fun linkPreviewImage(): String =
        linkPreviewImageUrl.ifEmpty { previewImageUrl }
            .ifEmpty { ogImage }
            .ifEmpty { thumbnailUrl }

    /**
     * Every image URL the grid tile may try, best first (1.0.61).
     *
     * The tile used to try exactly ONE url — the first host thumbnail —
     * so a dead thumbnail (or an item whose only copy sits on a host
     * [thumbnail] never looks at) rendered as a mute broken-image
     * placeholder forever, even when the full image, another host, or
     * the source image would have loaded. The web gallery's chain
     * (`getGalleryImageUrl`: host url → host thumbnail → sourceImageUrl)
     * never had that hole. This is that chain, thumbnail-first for
     * bandwidth: host thumbnails, host full images, the video host's
     * poster, a TeraBox-only image's direct link, and the source image
     * last. A Telegram post page is HTML, not an image, so it is never
     * a candidate; a video's TeraBox direct link is the mp4 itself, so
     * it is a candidate only for still images.
     */
    fun tileImageCandidates(preferredProvider: String): List<String> {
        val links = imageHosts
        val preferred = preferredProvider.trim().lowercase()
        val order = listOf(preferred) + links.keys.filter { it != preferred }
        val candidates = mutableListOf<String>()
        // a scene's texture is its picture (1.0.70) — first, before
        // any host link that points at the .spz itself
        if (isScene && textureUrl.isNotEmpty()) candidates += textureUrl
        for (key in order) {
            links[key]?.thumbnailUrl?.let { candidates += it }
        }
        for (key in order) {
            val link = links[key] ?: continue
            candidates += link.url
            candidates += link.displayUrl
            candidates += link.directUrl
        }
        candidates += videoThumbnailUrl
        if (!isVideo && !isAudio && !isScene) {
            candidates += videoHosts["terabox"]?.directUrl.orEmpty()
        }
        candidates += sourceImageUrl
        return candidates
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .filter { !isTelegramPostPageUrl(it) }
            .distinct()
    }

    /**
     * Every preview URL a link tile may try, best first (1.0.61): the
     * stored preview chain, then the same host/source chain a photo
     * tile uses — the web's `getLinkPreviewImage`
     * (linkPreviewImageUrl → gallery image url). A link whose stored
     * og:image rotted but whose source image still lives shows the
     * source image instead of a mute placeholder.
     */
    fun linkPreviewCandidates(preferredProvider: String): List<String> =
        (listOf(linkPreviewImageUrl, previewImageUrl, ogImage, thumbnailUrl) +
            tileImageCandidates(preferredProvider))
            .map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()

    /** the extra_metadata mirrors of the preview chain (no columns exist) */
    val previewImageUrl: String
        get() = extra["previewImageUrl"].asTextOrEmpty()

    val ogImage: String
        get() = extra["ogImage"].asTextOrEmpty()

    val thumbnailUrl: String
        get() = extra["thumbnailUrl"].asTextOrEmpty()

    /**
     * The self-healing refresh gate (`extra_metadata.linkPreviewRetryAt`,
     * epoch ms — the extension's `LINK_PREVIEW_RETRY_EXTRA_KEY`): while
     * it is in the future the item must not be re-scraped.
     */
    val linkPreviewRetryAt: Long?
        get() = extra["linkPreviewRetryAt"].asLongOrNull()

    /** the URL a link item opens — the saved URL first, canonical as fallback */
    val linkTargetUrl: String
        get() = linkUrl.ifEmpty { linkUrlCanonical }

    /**
     * A song: same hosts as video, `isAudio` in extra_metadata
     * separates it. The last two legs heal rows Android itself
     * mis-kinded before 1.0.69 (a yt-dlp mp3 inserted as kind
     * `image`, file_type `mp3`, no isAudio) — the shared
     * `isAudioMediaItem` rule: not a video, and the file type or
     * name is an audio extension. Read-side only; the Neon row is
     * never rewritten silently.
     */
    val isAudio: Boolean
        get() = extra["isAudio"].asBooleanOrFalse() ||
            fileType.startsWith("audio/") ||
            kind.trim().lowercase() == "audio" ||
            (!isVideo && (
                fileType.trim().lowercase() in AUDIO_EXTENSIONS ||
                    fileName.substringAfterLast('.', "").trim().lowercase() in AUDIO_EXTENSIONS
                ))

    /** a 3D scene row (the registry's scene kind: spz link or a model file) */
    val isScene: Boolean
        get() = spzUrl.isNotEmpty() || kind.trim().lowercase() == "scene" ||
            fileType.startsWith("model/")

    /**
     * The registry kind (`getMediaItemKind` in
     * `packages/shared/mediaFieldRegistry.js`, the branches a gallery
     * row can take): link / scene / audio / video / image.
     */
    val mediaKind: String
        get() = when {
            isLink || linkUrl.isNotEmpty() -> "link"
            isScene -> "scene"
            isAudio -> "audio"
            isVideo || fileType.startsWith("video/") -> "video"
            else -> "image"
        }

    /**
     * EXIF entries, key → value text; empty when none stored. The
     * column wins, the legacy extra mirror is the fallback — the
     * extension's own read order (`storage.js`: row.exif_metadata ||
     * extra.exifMetadata). Nested values (exifr keeps some as
     * objects/arrays) render as their JSON text instead of vanishing.
     */
    val exifEntries: List<Pair<String, String>>
        get() {
            val stored = exif.ifEmpty { extra["exifMetadata"].asJsonObjectOrEmpty() }
            return stored.entries
                .map { (key, value) ->
                    key to value.asTextOrEmpty().ifEmpty {
                        if (value is kotlinx.serialization.json.JsonNull) "" else value.toString()
                    }
                }
                .filter { it.second.isNotEmpty() && it.second != "null" }
                .sortedBy { it.first }
        }

    /**
     * The AI metadata status line (`extra_metadata.ai`): its stored
     * status (+ provider/model when present), or "" when no AI
     * metadata was ever generated — the detail screen says
     * "Not generated" for the empty case, never invents a status.
     */
    val aiStatusLine: String
        get() {
            val ai = extra["ai"].asJsonObjectOrEmpty()
            if (ai.isEmpty()) return ""
            val status = ai["status"].asTextOrEmpty()
            val provider = ai["provider"].asTextOrEmpty()
            val model = ai["model"].asTextOrEmpty()
            val who = listOf(provider, model).filter { it.isNotEmpty() }.joinToString(" · ")
            return listOf(status, who).filter { it.isNotEmpty() }.joinToString(" · ")
                .ifEmpty { "Stored" }
        }

    /** a vaulted item keeps its plaintext columns blank and carries encrypted metadata */
    val isVaulted: Boolean
        get() = extra["isVaulted"].asBooleanOrFalse() ||
            extra["encryptedMetadata"].asTextOrEmpty().isNotEmpty()

    val encryptedMetadata: String
        get() = extra["encryptedMetadata"].asTextOrEmpty()

    val encryptedMimeType: String
        get() = extra["encryptedMimeType"].asTextOrEmpty()

    val encryptedFileName: String
        get() = extra["encryptedFileName"].asTextOrEmpty()

    /** the telegram file id of the encrypted blob (telegram-hosted vault rows) */
    val encryptedBlobFileId: String
        get() = extra["encryptedBlobFileId"].asTextOrEmpty()

    val encryptedBlobMessageId: String
        get() = extra["encryptedBlobMessageId"].asTextOrEmpty()

    /** a direct http url of the encrypted blob (terabox-hosted vault rows) */
    val encryptedBlobUrl: String
        get() = extra["encryptedBlobUrl"].asTextOrEmpty()

    val vaultHosts: List<String>
        get() = extra["vaultHosts"].asJsonListOrEmpty()
            .ifEmpty { listOfNotNull(extra["vaultHost"].asTextOrEmpty().takeIf { it.isNotEmpty() }) }

    /** the TeraBox path the item was uploaded to (`extra_metadata.teraboxPath`) */
    val teraboxPath: String
        get() = extra["teraboxPath"].asTextOrEmpty()

    /**
     * The channel message ids a permanent delete must remove — the image and
     * video Telegram copies each carry their own `messageId` in
     * `extra_metadata.imageHosts/videoHosts.telegram`, and an Android upload
     * also keeps a top-level `telegramMessageId`. Same sources as the
     * extension's `deleteTelegramPosts` (`background.js:2938`).
     */
    val telegramMessageIds: List<String>
        get() = listOfNotNull(
            imageHosts["telegram"]?.messageId?.takeIf { it.isNotEmpty() },
            videoHosts["telegram"]?.messageId?.takeIf { it.isNotEmpty() },
            extra["telegramMessageId"].asTextOrEmpty().takeIf { it.isNotEmpty() },
        ).distinct()

    /** vault provenance markers — the restore path reads these, not the columns */
    val wasVaulted: Boolean
        get() = extra["wasVaulted"].asBooleanOrFalse()

    val vaultMode: String
        get() = extra["vaultMode"].asTextOrEmpty()

    val vaultedAt: String
        get() = extra["vaultedAt"].asTextOrEmpty()

    /** what the card shows as its title */
    val title: String
        get() = pageTitle.ifEmpty { fileName.ifEmpty { sourceImageUrl } }

    /**
     * The shape of the file, the way the grid needs it.
     *
     * The database knows the real width and height, so a panorama gets a wide
     * tile and a portrait a narrow one — the photo is never squashed into a
     * square. A file without a size falls back to a square.
     */
    val aspectRatio: Float
        get() = tileAspectRatio(width, height)

    /** how long the video runs, for the badge on the tile */
    val durationLabel: String
        get() = durationLabelOf(duration)

    /**
     * The poster frame of a video.
     *
     * A video has no image host, but the host that holds it may keep a frame
     * of its own (TeraBox does). The grid shows that frame when it has one.
     */
    val videoThumbnailUrl: String
        get() = videoHosts.values
            .firstNotNullOfOrNull { it.thumbnailUrl.takeIf { url -> url.isNotEmpty() } }
            .orEmpty()

    /**
     * The TeraBox file id for this item, when it lives on TeraBox.
     *
     * TeraBox dlinks embed the id: ?fid=<vuk>-<app>-<fs_id> — the trailing
     * segment IS the fs_id. The client uses it to mint a FRESH thumbnail
     * (via /api/list) and a fresh dlink (via /api/filemetas) once the
     * stored 8h links have expired.
     */
    val teraboxFsId: String
        get() {
            // the stored id wins — an Android upload writes it to
            // extra_metadata.teraboxFsId; the URL derivation below is the
            // fallback for rows the extension uploaded, which never stores it.
            val stored = extra["teraboxFsId"].asTextOrEmpty()
            if (stored.isNotEmpty()) return stored
            val candidates = listOf(
                videoHosts["terabox"]?.url,
                videoHosts["terabox"]?.directUrl,
                videoHosts["terabox"]?.displayUrl,
                videoHosts["terabox"]?.thumbnailUrl,
                videoThumbnailUrl,
            )
            for (url in candidates) {
                val id = com.imgvault.app.core.terabox.TeraBoxClient.fsIdFromUrl(url.orEmpty())
                if (id.isNotEmpty()) return id
            }
            return ""
        }

    companion object {
        const val DEFAULT_ASPECT_RATIO = 1f
        const val MIN_ASPECT_RATIO = 0.4f
        const val MAX_ASPECT_RATIO = 3f
    }
}

/**
 * The tile shape for stored dimensions, shared by the gallery and
 * the vault so both feeds shape a tile the same way. Missing or
 * nonsense dimensions get a square tile (never a collapsed one);
 * a real ratio is kept as-is and only clamped at extremes no feed
 * row can hold, so ordinary media shows in its original dimension.
 */
fun tileAspectRatio(width: Int?, height: Int?): Float {
    val w = width ?: return MediaItem.DEFAULT_ASPECT_RATIO
    val h = height ?: return MediaItem.DEFAULT_ASPECT_RATIO
    if (w <= 0 || h <= 0) return MediaItem.DEFAULT_ASPECT_RATIO
    return (w.toFloat() / h.toFloat())
        .coerceIn(MediaItem.MIN_ASPECT_RATIO, MediaItem.MAX_ASPECT_RATIO)
}

/**
 * The detail media card shape (1.0.82): the item's ORIGINAL aspect,
 * clamped only at extremes a phone card cannot hold (a 9:16 portrait
 * and a 16:9 landscape both pass through untouched). Outside the
 * clamp the pane letterboxes with ContentScale.Fit on the brand
 * surface — content is never cropped to fill the card.
 */
fun detailMediaAspectRatio(width: Int?, height: Int?): Float {
    val w = width ?: return MediaItem.DEFAULT_ASPECT_RATIO
    val h = height ?: return MediaItem.DEFAULT_ASPECT_RATIO
    if (w <= 0 || h <= 0) return MediaItem.DEFAULT_ASPECT_RATIO
    return (w.toFloat() / h.toFloat()).coerceIn(0.5f, 2.0f)
}

/** one host's link bundle */
@Serializable
data class HostLink(
    val url: String = "",
    val displayUrl: String = "",
    val directUrl: String = "",
    val deleteUrl: String = "",
    val messageId: String = "",
    val thumbnailUrl: String = "",
    val sourceKey: String = "",
    /**
     * The host's own file id (Filemoon filecode, uDrop file_id,
     * TeraBox fs_id) — the delete calls address the copy by this,
     * and the watch/direct URLs do not always carry it (uDrop's
     * never does). Stored in extra_metadata host entries as
     * `fileId` (TeraBox also `fs_id`); the mapper used to drop it,
     * which made every Filemoon/uDrop copy undeletable on Android
     * (parity #10/#11). Default keeps old cache blobs decoding.
     */
    val fileId: String = "",
) {
    val hasAnything: Boolean
        get() = url.isNotEmpty() || displayUrl.isNotEmpty() || directUrl.isNotEmpty() ||
            deleteUrl.isNotEmpty() || messageId.isNotEmpty() || thumbnailUrl.isNotEmpty() ||
            fileId.isNotEmpty()
}

/**
 * The display name of a host key — the extension's providerCatalog labels
 * (`packages/shared/providerCatalog.js`); an unknown key reads as itself,
 * never as a blank.
 */
fun hostLabel(key: String): String = when (key.trim().lowercase()) {
    "imgbb" -> "ImgBB"
    "pixvid" -> "Pixvid"
    "filemoon" -> "Filemoon"
    "udrop" -> "UDrop"
    "terabox" -> "TeraBox"
    "telegram" -> "Telegram"
    else -> key.trim()
}

/**
 * How long a video runs, in the unit a human reads.
 *
 * The length comes as seconds ("83", "83.5") — from a column for a normal
 * item and from the decrypted metadata for a vaulted one.
 */
fun durationLabelOf(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty()) return ""
    val seconds = text.toLongOrNull()
        ?: text.toDoubleOrNull()?.toLong()
        ?: return ""
    if (seconds < 0) return ""
    val minutes = seconds / 60
    val rest = seconds % 60
    return if (minutes > 0) "${minutes}:${rest.toString().padStart(2, '0')}" else "${rest}s"
}

/** map a `public.media_items` row (Neon: text values, column names) to an item */
fun Map<String, JsonElement>.toMediaItem(): MediaItem {
    fun column(name: String): JsonElement? = this[name]

    // `extra_metadata` is a jsonb column: with Neon-Raw-Text-Output it arrives
    // as the JSON TEXT, so it has to be read back into an object — otherwise
    // every vault flag and every host link stays invisible.
    val extra = column("extra_metadata").asJsonObjectOrEmpty()

    return MediaItem(
        id = column("id").asTextOrEmpty(),
        kind = column("kind").asTextOrEmpty(),
        isVideo = column("is_video").asBooleanOrFalse(),
        isLink = column("is_link").asBooleanOrFalse(),
        pageTitle = column("page_title").asTextOrEmpty().ifEmpty { extra["pageTitle"].asTextOrEmpty() },
        description = column("description").asTextOrEmpty().ifEmpty { extra["description"].asTextOrEmpty() },
        // `tags` is a text array: Neon hands it over as text ("[]", "[\"a\"]")
        tags = column("tags").asJsonListOrEmpty(),
        collectionId = column("collection_id").asTextOrEmpty().ifEmpty { null },
        internalAddedTimestamp = column("internal_added_timestamp").asTextOrEmpty(),
        sourceImageUrl = column("source_image_url").asTextOrEmpty(),
        sourcePageUrl = column("source_page_url").asTextOrEmpty(),
        fileName = column("file_name").asTextOrEmpty(),
        fileSize = column("file_size").asLongOrNull(),
        width = column("width").asTextOrEmpty().toIntOrNull(),
        height = column("height").asTextOrEmpty().toIntOrNull(),
        duration = column("duration").asTextOrEmpty(),
        fileType = column("file_type").asTextOrEmpty(),
        creationDate = column("creation_date").asTextOrEmpty(),
        sha256 = column("sha256").asTextOrEmpty(),
        pHash = column("p_hash").asTextOrEmpty(),
        aHash = column("a_hash").asTextOrEmpty(),
        dHash = column("d_hash").asTextOrEmpty(),
        pixvidUrl = column("pixvid_url").asTextOrEmpty().ifEmpty { extra["pixvidUrl"].asTextOrEmpty() },
        pixvidDeleteUrl = column("pixvid_delete_url").asTextOrEmpty(),
        imgbbUrl = column("imgbb_url").asTextOrEmpty().ifEmpty { extra["imgbbUrl"].asTextOrEmpty() },
        imgbbDeleteUrl = column("imgbb_delete_url").asTextOrEmpty(),
        imgbbThumbUrl = column("imgbb_thumb_url").asTextOrEmpty().ifEmpty { extra["imgbbThumbUrl"].asTextOrEmpty() },
        filemoonWatchUrl = column("filemoon_watch_url").asTextOrEmpty(),
        filemoonDirectUrl = column("filemoon_direct_url").asTextOrEmpty(),
        udropWatchUrl = column("udrop_watch_url").asTextOrEmpty(),
        udropDirectUrl = column("udrop_direct_url").asTextOrEmpty(),
        linkUrl = column("link_url").asTextOrEmpty(),
        linkUrlCanonical = column("link_url_canonical").asTextOrEmpty(),
        linkPreviewImageUrl = column("link_preview_image_url").asTextOrEmpty(),
        faviconUrl = column("favicon_url").asTextOrEmpty(),
        spzUrl = column("spz_url").asTextOrEmpty(),
        deletedAt = column("deleted_at").asTextOrEmpty(),
        fileTypeSource = column("file_type_source").asTextOrEmpty()
            .ifEmpty { extra["fileTypeSource"].asTextOrEmpty() },
        creationDateSource = column("creation_date_source").asTextOrEmpty()
            .ifEmpty { extra["creationDateSource"].asTextOrEmpty() },
        lastVisitedAt = column("last_visited_at").asTextOrEmpty()
            .ifEmpty { extra["lastVisitedAt"].asTextOrEmpty() },
        spzFileSize = column("spz_file_size").asLongOrNull(),
        textureUrl = column("texture_url").asTextOrEmpty()
            .ifEmpty { extra["textureUrl"].asTextOrEmpty() },
        textureFileSize = column("texture_file_size").asLongOrNull(),
        configJson = column("config_json").asTextOrEmpty(),
        createdAt = column("created_at").asTextOrEmpty(),
        updatedAt = column("updated_at").asTextOrEmpty(),
        exif = column("exif_metadata").asJsonObjectOrEmpty(),
        extra = extra,
    )
}
