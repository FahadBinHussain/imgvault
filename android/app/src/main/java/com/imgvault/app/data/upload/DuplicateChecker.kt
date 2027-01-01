package com.imgvault.app.data.upload

import com.imgvault.app.data.model.MediaItem
import java.net.URI

/**
 * Duplicate detection, ported from the extension's
 * `nextgen-extension/src/utils/duplicate-detector.js` (images) and
 * `storage.js` `findVideoDuplicateInItems` (videos) — same thresholds,
 * same match rules, same blocking behaviour.
 *
 * The extension blocks the upload when a duplicate is found and the user
 * can retry with "ignore duplicates". This is the same shape here: the
 * worker throws [DuplicateBlockedException] with the built message, the
 * queue row shows it FAILED with the reason, and "Upload anyway" re-runs
 * with [QueuedUpload.ignoreDuplicate].
 *
 * Pure Kotlin — no Android APIs — so the rules are pinned by JVM unit
 * tests (`DuplicateCheckerTest`), not by a live gallery.
 */

/** Thrown by the worker when the duplicate check blocks an upload. */
class DuplicateBlockedException(message: String) : Exception(message)

/** The file about to be uploaded, with everything the check needs. */
data class NewFileMetadata(
    val sha256: String = "",
    val pHash: String = "",
    val aHash: String = "",
    val dHash: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fileSize: Long = 0,
    val fileName: String = "",
    val sourceImageUrl: String = "",
    val sourcePageUrl: String = "",
    val isVideo: Boolean = false,
    /** video length in seconds, from the file header (1.0.50) — null when unprobed */
    val durationSec: Double? = null,
    /** where the file type came from — "Share intent MIME type" / "File extension" */
    val fileTypeSource: String = "",
    /** the file's own date (`file.lastModified()`) as ISO-8601 */
    val creationDate: String = "",
    /** where the creation date came from — "OS lastModified" */
    val creationDateSource: String = "",
    /** EXIF extracted at intake (parity #38) — JSON text, null when the image has none */
    val exifJson: String? = null,
)

data class DuplicateMatch(
    val item: MediaItem,
    val matchTypes: List<String>,
    val matchReason: String,
    val similarity: Double? = null,
    val matchCount: Int = 0,
    val visualStrength: String? = null,
    val matchedHashes: List<String> = emptyList(),
    val inTrash: Boolean = false,
)

data class DuplicateCheckResult(
    val isDuplicate: Boolean,
    val exactMatch: DuplicateMatch?,
    val visualMatch: DuplicateMatch?,
    val contextMatch: DuplicateMatch?,
    val allMatches: List<DuplicateMatch>,
    val possibleMatches: List<DuplicateMatch>,
)

/** Thresholds — identical to the extension's DuplicateDetector. */
private const val P_HASH_THRESHOLD = 100 // of 1024 bits
private const val A_HASH_THRESHOLD = 15 // of 64 bits
private const val D_HASH_THRESHOLD = 20 // of 64 bits
private const val ASPECT_RATIO_TOLERANCE = 0.25

private val CDN_HOSTS = listOf(
    "fbcdn.net", "imgur.com", "i.imgur.com", "cloudfront.net", "akamaihd.net",
    "gstatic.com", "googleusercontent.com", "wp.com", "amazonaws.com",
    "cloudinary.com", "imgix.net",
)
private val FACEBOOK_ESSENTIAL_PARAMS = setOf("fbid", "set", "id")
private val TRACKING_PARAMS = setOf(
    "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content",
    "gclid", "fbclid",
)

fun isRealHttpUrl(value: String): Boolean {
    val raw = value.trim()
    if (raw.isEmpty() || raw.startsWith("data:") || raw.startsWith("blob:")) return false
    return try {
        val uri = URI(raw)
        uri.scheme == "http" || uri.scheme == "https"
    } catch (_: Exception) {
        false
    }
}

/**
 * The extension's `URLNormalizer.normalize`: Facebook CDN keeps only its
 * essential params, other known CDNs lose the whole query string,
 * regular URLs pass through unchanged.
 */
fun normalizeUrlForDup(url: String): String {
    if (url.isEmpty() || !url.contains("://")) return url
    if (url.any { it.code in 0..0x1F || it.code in 0x7F..0x9F }) return url
    return try {
        val uri = URI(url)
        val host = uri.host ?: return url
        if (host.contains("fbcdn.net")) {
            val kept = uri.rawQuery
                ?.split("&")
                ?.mapNotNull { part ->
                    val eq = part.indexOf('=')
                    val key = if (eq >= 0) part.substring(0, eq) else part
                    if (key in FACEBOOK_ESSENTIAL_PARAMS) part else null
                }
                ?.joinToString("&")
                .orEmpty()
            val base = "${uri.scheme}://$host${uri.rawPath ?: ""}"
            if (kept.isEmpty()) base else "$base?$kept"
        } else if (CDN_HOSTS.any { host == it || host.endsWith(".$it") }) {
            "${uri.scheme}://$host${uri.rawPath ?: ""}"
        } else {
            url
        }
    } catch (_: Exception) {
        url
    }
}

/**
 * The extension's `canonicalizeLinkUrl` (storage.js): drop the fragment,
 * lowercase the host, drop tracking params, normalise default ports.
 */
fun canonicalizeLinkUrl(input: String): String {
    val raw = input.trim()
    if (raw.isEmpty()) return ""
    return try {
        val uri = URI(raw)
        val host = (uri.host ?: return raw).lowercase()
        val port = uri.port
        val defaultPort = (uri.scheme == "https" && port == 443) ||
            (uri.scheme == "http" && port == 80)
        val authority = if (port == -1 || defaultPort) host else "$host:$port"
        val query = uri.rawQuery
            ?.split("&")
            ?.filter { part ->
                val key = part.substringBefore('=')
                key !in TRACKING_PARAMS
            }
            ?.joinToString("&")
            .orEmpty()
        val path = (uri.rawPath ?: "").removeSuffix("/").ifEmpty { "/" }
        val base = "${uri.scheme}://$authority$path"
        if (query.isEmpty()) base else "$base?$query"
    } catch (_: Exception) {
        raw
    }
}

fun hammingDistance(hash1: String, hash2: String): Int {
    if (hash1.length != hash2.length) return Int.MAX_VALUE
    var distance = 0
    for (i in hash1.indices) if (hash1[i] != hash2[i]) distance++
    return distance
}

private fun isSystemItem(item: MediaItem) = item.id.startsWith("__imgvault_")

private fun isVaultedItem(item: MediaItem): Boolean {
    val raw = item.extra["isVaulted"]?.toString()?.trim('"')?.lowercase().orEmpty()
    return raw in setOf("true", "1", "yes")
}

private fun isPendingUpload(item: MediaItem): Boolean {
    val raw = item.extra["pendingUpload"]?.toString()?.trim('"')?.lowercase().orEmpty()
    return raw in setOf("true", "1", "yes")
}

private fun aspectRatio(width: Int, height: Int): Double? {
    if (width <= 0 || height <= 0) return null
    return width.toDouble() / height.toDouble()
}

private fun hasCompatibleAspectRatio(
    newMeta: NewFileMetadata,
    existing: MediaItem,
): Boolean {
    val newRatio = aspectRatio(newMeta.width, newMeta.height)
    val existingRatio = aspectRatio(existing.width ?: 0, existing.height ?: 0)
    if (newRatio == null || existingRatio == null) return true
    val diff = kotlin.math.abs(newRatio - existingRatio) / maxOf(newRatio, existingRatio)
    return diff <= ASPECT_RATIO_TOLERANCE
}

private data class HashComparison(
    val matchCount: Int,
    val avgSimilarity: Double,
    val matchedHashes: List<String>,
    val pHashMatched: Boolean,
)

/** Same as the extension's `compareHashes`. */
private fun compareHashes(newMeta: NewFileMetadata, existing: MediaItem): HashComparison {
    var matchCount = 0
    val matched = mutableListOf<String>()
    val similarities = mutableListOf<Double>()
    var pHashMatched = false
    if (existing.pHash.isNotEmpty() && newMeta.pHash.isNotEmpty()) {
        val distance = hammingDistance(newMeta.pHash, existing.pHash)
        val similarity = (1024 - distance) / 1024.0 * 100
        if (similarity.isFinite()) similarities.add(similarity)
        if (distance <= P_HASH_THRESHOLD) {
            matchCount++
            matched.add("pHash")
            pHashMatched = true
        }
    }
    if (existing.aHash.isNotEmpty() && newMeta.aHash.isNotEmpty()) {
        val distance = hammingDistance(newMeta.aHash, existing.aHash)
        val similarity = (64 - distance) / 64.0 * 100
        if (similarity.isFinite()) similarities.add(similarity)
        if (distance <= A_HASH_THRESHOLD) {
            matchCount++
            matched.add("aHash")
        }
    }
    if (existing.dHash.isNotEmpty() && newMeta.dHash.isNotEmpty()) {
        val distance = hammingDistance(newMeta.dHash, existing.dHash)
        val similarity = (64 - distance) / 64.0 * 100
        if (similarity.isFinite()) similarities.add(similarity)
        if (distance <= D_HASH_THRESHOLD) {
            matchCount++
            matched.add("dHash")
        }
    }
    val avg = if (similarities.isEmpty()) 0.0 else similarities.average()
    return HashComparison(matchCount, avg, matched, pHashMatched)
}

/** Same as the extension's `classifyVisualMatch`. */
private fun classifyVisualMatch(
    newMeta: NewFileMetadata,
    existing: MediaItem,
    compared: HashComparison,
): Triple<Boolean, String, String> {
    // returns (blocks, strength, reason)
    val aspectCompatible = hasCompatibleAspectRatio(newMeta, existing)
    if (!aspectCompatible && compared.matchCount < 3) {
        return Triple(
            false,
            "possible",
            "Single/partial visual hash match ignored because aspect ratios differ too much",
        )
    }
    if (compared.matchCount >= 3) {
        return Triple(true, "strong", "Strong visual match (3/3 hashes)")
    }
    if (compared.matchCount >= 2) {
        return if (compared.pHashMatched) {
            Triple(true, "likely", "Likely visual match (pHash + another hash)")
        } else {
            Triple(true, "review", "Likely visual match (2/3 hashes, review recommended)")
        }
    }
    if (compared.matchCount == 1) {
        return Triple(false, "possible", "Possible visual similarity (1/3 hashes)")
    }
    return Triple(false, "none", "")
}

/**
 * The image check — the extension's three phases. Candidates include
 * trashed rows (the extension checks active AND trash); system and
 * vaulted rows never count. The resumed upload's own row
 * ([excludeItemId], the video check's rule) never counts either: a
 * retry after an earlier attempt already landed the gallery row must
 * not duplicate-block on itself (1.0.101).
 */
fun checkImageDuplicates(
    newMeta: NewFileMetadata,
    existing: List<MediaItem>,
    excludeItemId: String = "",
): DuplicateCheckResult {
    val blocking = linkedMapOf<String, DuplicateMatch>()
    val possible = linkedMapOf<String, DuplicateMatch>()
    var exactMatch: DuplicateMatch? = null
    var visualMatch: DuplicateMatch? = null
    var contextMatch: DuplicateMatch? = null

    fun addMatch(
        img: MediaItem,
        type: String,
        reason: String,
        blocks: Boolean,
        similarity: Double? = null,
        matchCount: Int = 0,
        strength: String? = null,
        matchedHashes: List<String> = emptyList(),
    ): DuplicateMatch {
        val key = img.id.ifBlank { img.sha256.ifBlank { "${img.sourceImageUrl}|${img.sourcePageUrl}" } }
        val targetMap = if (blocks) blocking else possible
        val existingMatch = targetMap[key]
        if (existingMatch != null) {
            // Same item matched twice (e.g. exact SHA + visual): merge the
            // type AND the new call's numbers — the extension's addMatch
            // overwrites similarity / matchCount / hashResults with the
            // latest call, so a merged "exact + visual" match shows the
            // visual 100% / 3/3, not the exact call's empty defaults.
            if (type !in existingMatch.matchTypes) {
                val merged = existingMatch.copy(
                    matchTypes = existingMatch.matchTypes + type,
                    matchReason = existingMatch.matchReason + " + " + reason,
                    similarity = similarity ?: existingMatch.similarity,
                    matchCount = if (matchCount > 0) matchCount else existingMatch.matchCount,
                    visualStrength = strength ?: existingMatch.visualStrength,
                    matchedHashes = if (matchedHashes.isNotEmpty()) matchedHashes else existingMatch.matchedHashes,
                )
                targetMap[key] = merged
                return merged
            }
            return existingMatch
        }
        val match = DuplicateMatch(
            item = img,
            matchTypes = listOf(type),
            matchReason = reason,
            similarity = similarity,
            matchCount = matchCount,
            visualStrength = strength,
            matchedHashes = matchedHashes,
            inTrash = img.deletedAt.isNotBlank(),
        )
        targetMap[key] = match
        if (blocks) {
            when (type) {
                "context" -> if (contextMatch == null) contextMatch = match
                "exact" -> if (exactMatch == null) exactMatch = match
                "visual" -> if (visualMatch == null) visualMatch = match
            }
        }
        return match
    }

    val candidates = existing.filter {
        !isSystemItem(it) && !isVaultedItem(it) &&
            (excludeItemId.isEmpty() || it.id != excludeItemId)
    }

    // Phase 1: context — same normalized source URL + page URL.
    val normalizedSource = normalizeUrlForDup(newMeta.sourceImageUrl)
    val normalizedPage = normalizeUrlForDup(newMeta.sourcePageUrl)
    if (isRealHttpUrl(normalizedSource) && isRealHttpUrl(normalizedPage)) {
        for (img in candidates) {
            val existingSource = normalizeUrlForDup(img.sourceImageUrl)
            val existingPage = normalizeUrlForDup(img.sourcePageUrl)
            if (isRealHttpUrl(existingSource) && isRealHttpUrl(existingPage) &&
                existingSource == normalizedSource && existingPage == normalizedPage
            ) {
                addMatch(img, "context", "Same source URL + page URL", blocks = true)
            }
        }
    }

    // Phase 2: SHA-256 exact match.
    if (newMeta.sha256.isNotEmpty()) {
        val target = newMeta.sha256.trim().lowercase()
        for (img in candidates) {
            if (img.sha256.isNotEmpty() && img.sha256.trim().lowercase() == target) {
                addMatch(img, "exact", "Identical file (SHA-256)", blocks = true)
            }
        }
    }

    // Phase 3: perceptual hashes — images only, same as the extension.
    for (img in candidates) {
        if (img.isVideo) continue
        val compared = compareHashes(newMeta, img)
        val (blocks, strength, reason) = classifyVisualMatch(newMeta, img, compared)
        if (strength != "none") {
            addMatch(
                img,
                "visual",
                reason,
                blocks = blocks,
                similarity = compared.avgSimilarity,
                matchCount = compared.matchCount,
                strength = strength,
                matchedHashes = compared.matchedHashes,
            )
        }
    }

    val all = blocking.values.toList()
    return DuplicateCheckResult(
        isDuplicate = all.isNotEmpty(),
        exactMatch = exactMatch,
        visualMatch = visualMatch,
        contextMatch = contextMatch,
        allMatches = all,
        possibleMatches = possible.values.toList(),
    )
}

/**
 * The video check — the extension's `findVideoDuplicateInItems`. No
 * perceptual hashes for video, ever: same URL, same filename + size, or
 * same SHA-256. Skips system / vaulted / pending rows, and the resumed
 * upload's own row ([excludeItemId]).
 */
fun findVideoDuplicate(
    newMeta: NewFileMetadata,
    existing: List<MediaItem>,
    excludeItemId: String = "",
): DuplicateMatch? {
    val targetUrls = listOf(newMeta.sourcePageUrl, newMeta.sourceImageUrl)
        .filter { isRealHttpUrl(it) }
        .map { canonicalizeLinkUrl(it) }
    val targetSha = newMeta.sha256.trim().lowercase()
    for (item in existing) {
        if (isSystemItem(item) || isVaultedItem(item)) continue
        if (excludeItemId.isNotEmpty() && item.id == excludeItemId) continue
        if (isPendingUpload(item)) continue
        // audio/scene rows ride this matcher too (1.0.69) — a song
        // or scene re-share blocks on URL/sha/name+size like a video
        val isVideo = item.isVideo || item.isAudio || item.isScene ||
            (item.fileType.startsWith("video/") || item.fileType.startsWith("audio/"))
        if (!isVideo) continue
        val itemUrls = listOf(item.sourcePageUrl, item.sourceImageUrl)
            .filter { isRealHttpUrl(it) }
            .map { canonicalizeLinkUrl(it) }
        val urlMatch = targetUrls.isNotEmpty() && itemUrls.any { it in targetUrls }
        val fileMatch = newMeta.fileName.isNotEmpty() && newMeta.fileSize > 0 &&
            item.fileName.trim() == newMeta.fileName.trim() &&
            (item.fileSize ?: 0L) == newMeta.fileSize
        val hashMatch = targetSha.isNotEmpty() && item.sha256.isNotEmpty() &&
            item.sha256.trim().lowercase() == targetSha
        if (urlMatch || fileMatch || hashMatch) {
            val reason = when {
                urlMatch && (fileMatch || hashMatch) -> "Same video URL and file contents"
                urlMatch -> "Same video source/page URL"
                hashMatch -> "Identical video file (SHA-256)"
                else -> "Same video filename and file size"
            }
            val types = buildList {
                if (urlMatch) add("context")
                if (fileMatch) add("exact")
                if (hashMatch) add("exact")
                add("video")
            }
            return DuplicateMatch(
                item = item,
                matchTypes = types,
                matchReason = reason,
                inTrash = item.deletedAt.isNotBlank(),
            )
        }
    }
    return null
}

/** The extension's `buildDuplicateError` message, same shape and wording. */
fun buildDuplicateError(result: DuplicateCheckResult): String {
    val total = result.allMatches.size
    val sb = StringBuilder()
    sb.append("Duplicate image detected! ($total unique item${if (total != 1) "s" else ""} found)\n\n")
    if (total > 0) {
        sb.append("Matches:\n")
        result.allMatches.take(5).forEachIndexed { i, match ->
            val labels = buildList {
                if ("exact" in match.matchTypes) add("exact file")
                if ("context" in match.matchTypes) add("same source")
                if ("visual" in match.matchTypes) add("${match.visualStrength ?: "likely"} visual")
            }
            val location = if (match.inTrash) "in trash" else "in gallery"
            val title = if (match.item.pageTitle.isNotBlank()) " - ${match.item.pageTitle}" else ""
            sb.append("  ${i + 1}. ${labels.joinToString(", ")} ($location)$title\n")
            if ("visual" in match.matchTypes) {
                val similarity = match.similarity?.let { "%.1f".format(it) } ?: "0"
                sb.append(
                    "     Visual: $similarity% similar " +
                        "(${match.matchCount}/3 hashes: ${match.matchedHashes.joinToString(", ").ifEmpty { "unknown" }})\n",
                )
            }
        }
        if (total > 5) sb.append("  ... and ${total - 5} more\n")
    } else {
        when {
            result.contextMatch != null -> sb.append("✗ Same image from same page already exists")
            result.exactMatch != null -> sb.append("✗ Identical file already exists (SHA-256 match)")
            result.visualMatch != null -> {
                val similarity = result.visualMatch.similarity?.let { "%.1f".format(it) } ?: "0"
                sb.append(
                    "✗ Visually similar image found ($similarity% similar, " +
                        "${result.visualMatch.matchCount}/3 hashes matched: " +
                        "${result.visualMatch.matchedHashes.joinToString(", ").ifEmpty { "unknown" }})",
                )
            }
        }
    }
    return sb.toString().trimEnd()
}

/** The video equivalent — one match, one line, same wording as the extension. */
fun buildVideoDuplicateError(match: DuplicateMatch): String {
    val location = if (match.inTrash) "in trash" else "in gallery"
    val title = if (match.item.pageTitle.isNotBlank()) " - ${match.item.pageTitle}" else ""
    return "Duplicate video detected! ${match.matchReason} ($location)$title"
}
