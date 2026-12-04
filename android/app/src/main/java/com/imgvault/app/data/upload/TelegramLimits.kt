package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException

/**
 * Telegram Bot API limits + the per-host upload caps — a Kotlin port of
 * `packages/shared/telegramLimits.js` and
 * `packages/shared/hostUploadLimits.js`, which stay the source of truth.
 *
 * The Bot API rules:
 *   - sendVideo    : 50 MB (mp4 only — the hotlink path)
 *   - sendDocument : reads back through getFile, which stops at 20 MB
 *   - images are ALWAYS documents (byte fidelity beats the recompressed
 *     photo CDN variant — that is the phase-0 image decision)
 *   - native MTProto (2 GB) needs a native host, which Android has no
 *     route to — the constant is documented, never used to raise a cap.
 *
 * Everything here is pure, so the unit tests pin the numbers without a
 * bot token, a channel, or a network.
 */

/** Bot API sendVideo cap — an mp4 over this is refused, not truncated. */
const val TELEGRAM_UPLOAD_MAX_BYTES: Long = 50L * 1024 * 1024

/** Bot API getFile read-back cap — a document over this uploads fine but can never be read back. */
const val TELEGRAM_GETFILE_MAX_BYTES: Long = 20L * 1024 * 1024

/** Native MTProto cap — Android has no native host, so this never applies here. */
const val TELEGRAM_NATIVE_MAX_BYTES: Long = 2000L * 1024 * 1024

private val IMAGE_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff", "avif", "heic",
)

private fun extensionOf(fileName: String): String {
    val base = fileName.split("/").last().split("?").first()
    val dot = base.lastIndexOf('.')
    return if (dot > -1) base.substring(dot + 1).lowercase() else ""
}

/** Human readable size for error messages — identical to the JS on every platform. */
fun formatBytesForError(bytes: Long): String {
    // Locale.US: "%.1f" in a comma-decimal locale would print "20,0 MB".
    if (bytes >= 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.2f GB", bytes.toDouble() / (1024 * 1024 * 1024))
    if (bytes >= 1024 * 1024) return String.format(java.util.Locale.US, "%.1f MB", bytes.toDouble() / (1024 * 1024))
    if (bytes >= 1024) return "${bytes / 1024} KB"
    return "$bytes B"
}

/**
 * `video` for the h264/hotlink path, `document` for everything else.
 * Only mp4 gets the hotlink path — the spike proved other containers
 * arrive as a `document` with no CDN mp4, so .webm + .mkv + .mov all
 * stay documents.
 */
fun telegramUploadField(fileName: String = "", mimeType: String = ""): String {
    val ext = extensionOf(fileName)
    if (ext == "mp4") return "video"
    if (ext in IMAGE_EXTENSIONS) return "document"
    if (mimeType.lowercase() == "video/mp4") return "video"
    return "document"
}

/** `sendVideo` for mp4, `sendDocument` for everything else. */
fun telegramUploadMethod(fileName: String = "", mimeType: String = ""): String =
    if (telegramUploadField(fileName, mimeType) == "video") "sendVideo" else "sendDocument"

/**
 * Gate BEFORE the upload, so an unserveable item is never created.
 *  - sendVideo: 50 MB cap
 *  - sendDocument: 20 MB, because reading it back goes through getFile
 * Exactly at the cap passes — the cap is a ceiling, not a fence.
 */
fun assertTelegramUploadSize(sizeBytes: Long, fileName: String = "", mimeType: String = "") {
    val field = telegramUploadField(fileName, mimeType)
    val max = if (field == "video") TELEGRAM_UPLOAD_MAX_BYTES else TELEGRAM_GETFILE_MAX_BYTES
    if (sizeBytes <= max) return
    if (field == "video") {
        throw ImgVaultException(
            "Telegram upload cap: ${formatBytesForError(sizeBytes)} is over the " +
                "${formatBytesForError(max)} Bot API limit (file: ${fileName.ifEmpty { "video.mp4" }}). " +
                "Larger videos need another host.",
        )
    }
    throw ImgVaultException(
        "Telegram getFile gate: ${formatBytesForError(sizeBytes)} is over the " +
            "${formatBytesForError(max)} getFile limit (file: ${fileName.ifEmpty { "file" }}), " +
            "so this upload could never be read back. " +
            "Keep files at or under 20 MB for Telegram or use another host.",
    )
}

/**
 * One host's size ceiling for this file, or null when the host publishes
 * none — a host with no published cap is UNCAPPED, and the server's own
 * rejection surfaces loudly instead of an invented number. The caps
 * come from the shared catalog (`packages/shared/providerCatalog.js`):
 * Telegram is the only video host with one (20 MB documents /
 * 50 MB mp4); ImgBB's 32 MB cap is the one its own uploader already
 * enforces (`IMGBB_MAX_BYTES`). TeraBox, Pixvid, Filemoon and uDrop
 * publish no cap.
 */
data class HostUploadLimit(
    val hostKey: String,
    val label: String,
    val maxBytes: Long,
    val note: String,
)

fun describeHostUploadLimit(
    destination: UploadDestination,
    fileName: String = "",
    mimeType: String = "",
): HostUploadLimit? = when (destination) {
    UploadDestination.TELEGRAM -> {
        val asVideo = telegramUploadField(fileName, mimeType) == "video"
        HostUploadLimit(
            hostKey = "telegram",
            label = "Telegram",
            maxBytes = if (asVideo) TELEGRAM_UPLOAD_MAX_BYTES else TELEGRAM_GETFILE_MAX_BYTES,
            note = "the Bot API reads files back through getFile, which stops at 20 MB; " +
                "mp4 videos are capped at 50 MB by sendVideo",
        )
    }
    UploadDestination.IMGBB -> HostUploadLimit(
        hostKey = "imgbb",
        label = "ImgBB",
        maxBytes = IMGBB_MAX_BYTES,
        note = "ImgBB rejects images over 32 MB",
    )
    UploadDestination.TERABOX, UploadDestination.PIXVID,
    UploadDestination.FILEMOON, UploadDestination.UDROP -> null
}

/**
 * A host that cannot take this file for a reason other than size: the
 * shared catalog marks Filemoon `videoOnly` (a non-video upload fails
 * server-side with 'Not video file format', proven live) — so a
 * non-video file is refused up front with the reason named instead of
 * after the bytes went out. No other host publishes a kind rule.
 */
fun describeHostKindRejection(
    destination: UploadDestination,
    mimeType: String = "",
): String? {
    // No mime known yet (the modal before the file is read) — nothing
    // to reject on; the worker re-checks with the real mime.
    if (destination == UploadDestination.FILEMOON && mimeType.isNotEmpty() && !mimeType.startsWith("video/")) {
        return "Filemoon only takes video files — this one is $mimeType."
    }
    return null
}

data class HostUploadRejection(
    val destination: UploadDestination,
    val reason: String,
)

data class HostUploadPartition(
    val accepted: List<UploadDestination>,
    val rejected: List<HostUploadRejection>,
)

/**
 * Split the selected hosts into the ones that can take this file and
 * the ones that physically cannot — BEFORE the first byte goes out.
 * A rejected host is skipped loudly (the reason names the host, the
 * file size and the cap); an uncapped host always passes through.
 */
fun partitionHostsByUploadLimit(
    destinations: List<UploadDestination>,
    sizeBytes: Long,
    fileName: String = "",
    mimeType: String = "",
): HostUploadPartition {
    val accepted = mutableListOf<UploadDestination>()
    val rejected = mutableListOf<HostUploadRejection>()
    for (destination in destinations) {
        val kindReason = describeHostKindRejection(destination, mimeType)
        if (kindReason != null) {
            rejected += HostUploadRejection(destination, kindReason)
            continue
        }
        val limit = describeHostUploadLimit(destination, fileName, mimeType)
        if (limit != null && sizeBytes > limit.maxBytes) {
            rejected += HostUploadRejection(
                destination,
                "${limit.label} cannot take this file: ${formatBytesForError(sizeBytes)} " +
                    "is over its ${formatBytesForError(limit.maxBytes)} limit (${limit.note}).",
            )
        } else {
            accepted += destination
        }
    }
    return HostUploadPartition(accepted, rejected)
}

/**
 * The single-destination form for the worker: the chosen host either
 * takes this file or the upload fails HERE, before any byte is sent,
 * with the reason named — never a silent send toward a host that will
 * refuse it.
 */
fun checkHostUploadLimit(
    destination: UploadDestination,
    sizeBytes: Long,
    fileName: String = "",
    mimeType: String = "",
) {
    val partition = partitionHostsByUploadLimit(listOf(destination), sizeBytes, fileName, mimeType)
    val rejection = partition.rejected.firstOrNull() ?: return
    throw ImgVaultException(rejection.reason)
}

/**
 * A t.me post page is not playable media — the extension's video link
 * picker skips it for directUrl so the player falls to a host with
 * real bytes instead of mounting an HTML page in a `<video>`. A
 * private Telegram channel stores its post page as the direct link
 * (no public CDN url exists), so the grid must skip exactly that.
 */
fun isTelegramPostPageUrl(url: String): Boolean {
    val lower = url.trim().lowercase()
    return lower.startsWith("https://t.me/") || lower.startsWith("http://t.me/")
}
