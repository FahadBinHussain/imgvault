package com.imgvault.app.ui.gallery

import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.upload.MissingHostRetryConfig
import com.imgvault.app.data.upload.destinationForHostKey
import com.imgvault.app.data.upload.isTelegramPostPageUrl
import com.imgvault.app.data.upload.missingHostRetryPlan
import com.imgvault.app.data.upload.storedSceneHostKeys
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The detail screen's field mapping (1.0.67) — pure logic, pinned by
 * `DetailFieldsTest`. The field set is the extension's registry
 * (`packages/shared/mediaFieldRegistry.js`): every field the item
 * actually carries is shown, a missing value reads "Not stored"
 * where the mockup keeps the row (hashes, EXIF, AI) and the row is
 * omitted where it would be noise (no source page = no Source
 * section). Nothing is fabricated: no channel name the row does not
 * carry, no date the row does not hold.
 */

/** one label/value row in a detail card; [note] is the small second line */
data class DetailRow(
    val label: String,
    val value: String,
    val note: String = "",
    val openUrl: String = "",
)

/** one host's copy state in the Host copies card */
data class HostCopyRow(
    val key: String,
    val label: String,
    val stored: Boolean,
    val statusLine: String,
    val detailLine: String,
    val openUrl: String = "",
    val downloadUrl: String = "",
    /** parity #14: a Missing capable row may offer Retry */
    val retryEligible: Boolean = false,
    /** why Retry is not offered, named on the row ("" when eligible/stored) */
    val retryReason: String = "",
    /** the surviving source a retry would upload from */
    val retrySourceLabel: String = "",
)

/** "37.4 MB" — the mockup's size shape */
fun formatDetailBytes(bytes: Long?): String {
    if (bytes == null || bytes < 0) return "Not stored"
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}

/** "39,214,083 bytes" — the exact count under the rounded size */
fun formatExactBytes(bytes: Long?): String =
    if (bytes == null) "" else String.format(Locale.US, "%,d bytes", bytes)

private val DETAIL_DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.US)

private val DETAIL_DAY_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)

/**
 * A stored timestamp as "Dec 17, 2026 · 8:21 PM" in the phone's zone.
 * The row holds a few shapes (ISO instant, offset, Neon space form,
 * epoch millis); an unparseable stamp is shown as stored, never
 * guessed into a different date.
 */
fun formatDetailDate(stamp: String, zone: ZoneId = ZoneId.systemDefault()): String {
    val text = stamp.trim()
    if (text.isEmpty()) return "Not stored"
    val instant = parseStamp(text) ?: return text
    return DETAIL_DATE_FORMAT.format(instant.atZone(zone))
}

/** "Added Thu, Dec 17 · 8:21 PM" — the header subtitle shape */
fun formatAddedLine(stamp: String, zone: ZoneId = ZoneId.systemDefault()): String {
    val text = stamp.trim()
    if (text.isEmpty()) return ""
    val instant = parseStamp(text) ?: return ""
    val zoned = instant.atZone(zone)
    val time = DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(zoned)
    return "Added ${DETAIL_DAY_FORMAT.format(zoned)} · $time"
}

private fun parseStamp(text: String): Instant? {
    text.toLongOrNull()?.let { millis ->
        // epoch millis (internal_added_timestamp can arrive as one)
        if (millis > 1_000_000_000_000L) return Instant.ofEpochMilli(millis)
        if (millis > 1_000_000_000L) return Instant.ofEpochSecond(millis)
    }
    runCatching { return Instant.parse(text) }
    runCatching { return OffsetDateTime.parse(text).toInstant() }
    // Neon space form: "2026-12-17 14:21:08.123+00"
    val isoish = text.replace(' ', 'T')
    runCatching { return OffsetDateTime.parse(isoish).toInstant() }
    runCatching {
        return LocalDateTime.parse(isoish.substringBefore('.').substringBefore('+'))
            .atZone(ZoneId.systemDefault()).toInstant()
    }
    runCatching {
        return java.time.LocalDate.parse(text.take(10))
            .atStartOfDay(ZoneId.systemDefault()).toInstant()
    }
    return null
}

/** "23.4 seconds" / "1:23" — the stored duration, humanised */
fun formatDetailDuration(raw: String): String {
    val seconds = raw.trim().toDoubleOrNull() ?: return "Not stored"
    if (seconds < 0) return "Not stored"
    return if (seconds < 60) {
        val rounded = String.format(Locale.US, "%.1f", seconds).removeSuffix(".0")
        "$rounded seconds"
    } else {
        val total = seconds.toLong()
        "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
    }
}

/** the kind word in the header + chips: Video / Image / Song / Link / 3D Scene */
fun detailKindLabel(item: MediaItem): String = when (item.mediaKind) {
    "video" -> "Video"
    "audio" -> "Song"
    "link" -> "Link"
    "scene" -> "3D Scene"
    else -> "Image"
}

/** the meta chips under the title: kind, format, size, dimensions, duration, source host */
fun detailChips(item: MediaItem): List<String> {
    val chips = mutableListOf(detailKindLabel(item))
    val extension = item.fileName.substringAfterLast('.', "").trim().uppercase()
    if (extension.isNotEmpty() && extension.length <= 5) chips += extension
    item.fileSize?.let { chips += formatDetailBytes(it) }
    if (item.width != null && item.height != null && item.width > 0 && item.height > 0) {
        chips += "${item.width} × ${item.height}"
    }
    if (item.durationLabel.isNotEmpty()) chips += item.durationLabel
    val sourceHost = hostOf(item.sourcePageUrl)
    if (sourceHost.isNotEmpty()) chips += "from $sourceHost"
    return chips
}

fun hostOf(url: String): String {
    val text = url.trim()
    if (text.isEmpty()) return ""
    return text.substringAfter("://", text).substringBefore('/').substringBefore('?')
        .removePrefix("www.")
}

/** a URL shortened for a row: host + tail, the full one stays tappable */
fun shortUrl(url: String, maxLength: Int = 42): String {
    val text = url.trim().removePrefix("https://").removePrefix("http://")
    if (text.length <= maxLength) return text
    val head = text.take(maxLength / 2)
    val tail = text.takeLast(maxLength / 2 - 3)
    return "$head…$tail"
}

/**
 * The Host copies rows for the item's kind. Video/audio ride the
 * video hosts (TeraBox, Telegram, Filemoon, uDrop — the mockup's
 * order); images ride the image hosts plus the two document hosts
 * (Pixvid, ImgBB, TeraBox, Telegram). A host with no copy is a
 * Missing row, not an absent one. Scenes ride the 3D hosts
 * (uDrop, TeraBox, Telegram — parity #14 added their card so a
 * missing scene leg can retry like any other). Link items have no
 * host-copy card.
 *
 * [retryConfig] is the credential snapshot the Missing rows judge
 * Retry eligibility with; the default (nothing configured) keeps
 * pure callers/tests honest — every Missing row then names its
 * missing key instead of pretending a retry could run.
 */
fun detailHostCopies(
    item: MediaItem,
    retryConfig: MissingHostRetryConfig = MissingHostRetryConfig(),
): List<HostCopyRow> = when (item.mediaKind) {
    "video" -> listOf("terabox", "telegram", "filemoon", "udrop")
        .map { key -> hostCopyRow(item, key, video = true, retryConfig) }
    // filemoon rejects audio — a song never has a filemoon copy,
    // so the row would be a permanent fake Missing
    "audio" -> listOf("terabox", "telegram", "udrop")
        .map { key -> hostCopyRow(item, key, video = true, retryConfig) }
    "image" -> listOf("pixvid", "imgbb", "terabox", "telegram")
        .map { key -> hostCopyRow(item, key, video = false, retryConfig) }
    "scene" -> listOf("udrop", "terabox", "telegram")
        .map { key -> sceneHostCopyRow(item, key, retryConfig) }
    else -> emptyList()
}

private fun retryFields(
    item: MediaItem,
    key: String,
    retryConfig: MissingHostRetryConfig,
): Triple<Boolean, String, String> {
    val destination = destinationForHostKey(key) ?: return Triple(false, "", "")
    val plan = missingHostRetryPlan(item, destination, retryConfig)
    return Triple(plan.eligible, plan.reason, plan.sourceLabel)
}

private fun sceneHostCopyRow(
    item: MediaItem,
    key: String,
    retryConfig: MissingHostRetryConfig,
): HostCopyRow {
    val label = hostLabel(key)
    val stored = key in storedSceneHostKeys(item)
    if (!stored) {
        val (eligible, reason, source) = retryFields(item, key, retryConfig)
        return HostCopyRow(
            key = key,
            label = label,
            stored = false,
            statusLine = "Missing · no scene copy on this host",
            detailLine = if (eligible) {
                "Retry uploads the bundle from $source"
            } else {
                reason
            },
            retryEligible = eligible,
            retryReason = reason,
            retrySourceLabel = source,
        )
    }
    val sceneFiles = item.extra["sceneFiles"].asJsonObjectOrEmpty()
    val parts = sceneFiles[key].asJsonObjectOrEmpty()
    val spzId = parts["spz"].asJsonObjectOrEmpty()["fileId"].asTextOrEmpty()
    val hasTexture = parts["texture"].asJsonObjectOrEmpty().isNotEmpty() ||
        item.textureUrl.isNotEmpty()
    val link = item.videoHosts[key]
    val openUrl = link?.displayUrl.orEmpty().ifEmpty { link?.url.orEmpty() }
        .ifEmpty { if (key == storedSceneHostKeys(item).firstOrNull()) item.spzUrl else "" }
    val bits = mutableListOf<String>()
    bits += if (hasTexture) "scene + texture" else "scene file"
    if (spzId.isNotEmpty()) bits += "file id $spzId"
    return HostCopyRow(
        key = key,
        label = label,
        stored = true,
        statusLine = "Stored · ${bits.joinToString(" · ")}",
        detailLine = shortUrl(openUrl),
        openUrl = openUrl,
    )
}

private fun hostCopyRow(
    item: MediaItem,
    key: String,
    video: Boolean,
    retryConfig: MissingHostRetryConfig,
): HostCopyRow {
    val link = if (video) item.videoHosts[key] else item.imageHosts[key]
        ?: item.videoHosts[key]
    val label = hostLabel(key)
    if (link == null || !link.hasAnything) {
        val (eligible, reason, source) = retryFields(item, key, retryConfig)
        return HostCopyRow(
            key = key,
            label = label,
            stored = false,
            statusLine = "Missing · no copy on this host",
            detailLine = if (eligible) {
                "Retry uploads from $source"
            } else {
                reason.ifEmpty {
                    if (video) "No watch / direct link yet" else "No link yet"
                }
            },
            retryEligible = eligible,
            retryReason = reason,
            retrySourceLabel = source,
        )
    }
    val watch = link.displayUrl.ifEmpty { link.url }
    val direct = link.directUrl
    val openUrl = watch.ifEmpty { direct }
    // a t.me post page is HTML, not a downloadable file
    val downloadUrl = when {
        direct.isNotEmpty() && !isTelegramPostPageUrl(direct) -> direct
        !video && link.url.isNotEmpty() && !isTelegramPostPageUrl(link.url) -> link.url
        else -> ""
    }
    val (status, detail) = when (key) {
        "terabox" -> {
            val where = item.teraboxPath.ifEmpty { "on TeraBox" }
            val bits = mutableListOf<String>()
            if (item.teraboxFsId.isNotEmpty()) bits += "fs_id ${item.teraboxFsId}"
            bits += when {
                watch.isNotEmpty() && direct.isNotEmpty() -> "watch + direct link"
                direct.isNotEmpty() -> "direct link"
                watch.isNotEmpty() -> "watch link"
                else -> "stored link"
            }
            "Stored · $where" to bits.joinToString(" · ")
        }
        "telegram" -> {
            val message = link.messageId.ifEmpty {
                item.telegramMessageIds.firstOrNull().orEmpty()
            }
            val status = if (message.isNotEmpty()) {
                "Stored · message $message"
            } else {
                "Stored"
            }
            status to shortUrl(openUrl)
        }
        "filemoon", "udrop" -> {
            val bits = when {
                watch.isNotEmpty() && direct.isNotEmpty() -> "watch + direct link"
                direct.isNotEmpty() -> "direct link"
                else -> "watch link"
            }
            "Stored · $bits" to shortUrl(openUrl)
        }
        else -> "Stored" to shortUrl(openUrl)
    }
    return HostCopyRow(
        key = key,
        label = label,
        stored = true,
        statusLine = status,
        detailLine = detail,
        openUrl = openUrl,
        downloadUrl = downloadUrl,
    )
}

/** the Source card rows (empty = no card) */
fun detailSourceRows(item: MediaItem): List<DetailRow> {
    val rows = mutableListOf<DetailRow>()
    if (item.mediaKind == "link") {
        if (item.linkTargetUrl.isNotEmpty()) {
            rows += DetailRow("Link", shortUrl(item.linkTargetUrl, 52), openUrl = item.linkTargetUrl)
        }
        if (item.linkPreviewImageUrl.isNotEmpty() || item.linkPreviewImage().isNotEmpty()) {
            val preview = item.linkPreviewImage()
            rows += DetailRow("Preview image", shortUrl(preview, 52), openUrl = preview)
        }
        if (item.faviconUrl.isNotEmpty()) {
            rows += DetailRow("Favicon", shortUrl(item.faviconUrl, 52), openUrl = item.faviconUrl)
        }
        rows += DetailRow("Last visited", formatDetailDate(item.lastVisitedAt))
        return rows
    }
    if (item.sourcePageUrl.isNotEmpty()) {
        rows += DetailRow("Source page", shortUrl(item.sourcePageUrl, 52), openUrl = item.sourcePageUrl)
    }
    if (item.sourceImageUrl.isNotEmpty()) {
        rows += DetailRow("Source image", shortUrl(item.sourceImageUrl, 52), openUrl = item.sourceImageUrl)
    }
    return rows
}

/** the File & dates card rows */
fun detailFileRows(item: MediaItem): List<DetailRow> {
    val rows = mutableListOf<DetailRow>()
    if (item.mediaKind == "scene") {
        if (item.spzUrl.isNotEmpty()) {
            rows += DetailRow(
                "Scene file (.spz)",
                shortUrl(item.spzUrl, 52),
                note = item.spzFileSize?.let { formatDetailBytes(it) }.orEmpty(),
                openUrl = item.spzUrl,
            )
        }
        if (item.textureUrl.isNotEmpty()) {
            rows += DetailRow(
                "Texture",
                shortUrl(item.textureUrl, 52),
                note = item.textureFileSize?.let { formatDetailBytes(it) }.orEmpty(),
                openUrl = item.textureUrl,
            )
        }
        rows += DetailRow(
            "Scene config",
            if (item.configJson.isNotBlank()) "Stored" else "Not stored",
        )
    }
    rows += DetailRow("File name", item.fileName.ifEmpty { "Not stored" })
    rows += DetailRow(
        "Type",
        item.fileType.ifEmpty { "Not stored" },
        note = item.fileTypeSource,
    )
    rows += DetailRow(
        "Size",
        formatDetailBytes(item.fileSize),
        note = formatExactBytes(item.fileSize),
    )
    if (item.width != null && item.height != null && item.width > 0 && item.height > 0) {
        val shape = when {
            item.height > item.width -> "portrait"
            item.width > item.height -> "landscape"
            else -> "square"
        }
        rows += DetailRow("Dimensions", "${item.width} × ${item.height} · $shape")
    }
    if (item.mediaKind == "video" || item.mediaKind == "audio") {
        rows += DetailRow("Duration", formatDetailDuration(item.duration))
    }
    rows += DetailRow(
        "Created",
        formatDetailDate(item.creationDate),
        note = item.creationDateSource,
    )
    rows += DetailRow("Added", formatDetailDate(item.internalAddedTimestamp.ifEmpty { item.createdAt }))
    if (item.updatedAt.isNotEmpty()) {
        rows += DetailRow("Updated", formatDetailDate(item.updatedAt))
    }
    if (item.deletedAt.isNotEmpty()) {
        rows += DetailRow("Deleted", formatDetailDate(item.deletedAt))
    }
    return rows
}

/** the Technical card rows — hashes, EXIF, vault + AI state, all honest */
fun detailTechnicalRows(item: MediaItem): List<DetailRow> {
    val rows = mutableListOf<DetailRow>()
    rows += DetailRow("Item ID", item.id.ifEmpty { "Not stored" })
    rows += DetailRow("Kind", item.mediaKind)
    rows += DetailRow("SHA-256", item.sha256.ifEmpty { "Not stored" })
    rows += DetailRow("pHash", item.pHash.ifEmpty { "Not stored" })
    rows += DetailRow("aHash", item.aHash.ifEmpty { "Not stored" })
    rows += DetailRow("dHash", item.dHash.ifEmpty { "Not stored" })
    val exif = item.exifEntries
    if (exif.isEmpty()) {
        rows += DetailRow("EXIF", "None stored")
    } else {
        exif.forEach { (key, value) -> rows += DetailRow("EXIF · $key", value) }
    }
    rows += DetailRow(
        "Vault",
        when {
            item.isVaulted -> "Vaulted" + if (item.vaultedAt.isNotEmpty()) {
                " · ${formatDetailDate(item.vaultedAt)}"
            } else {
                ""
            }
            item.wasVaulted -> "Was vaulted" + if (item.vaultMode.isNotEmpty()) {
                " · ${item.vaultMode}"
            } else {
                ""
            }
            else -> "Not vaulted"
        },
    )
    rows += DetailRow(
        "AI metadata",
        item.aiStatusLine.ifEmpty { "Not generated" },
    )
    return rows
}
