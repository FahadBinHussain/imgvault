package com.imgvault.app.data.upload

/**
 * The shared provider catalog — a Kotlin port of
 * `packages/shared/providerCatalog.js` (+ the caps in
 * `packages/shared/hostUploadLimits.js` and `telegramLimits.js`),
 * which stay the source of truth for the numbers.
 *
 * This file is the SINGLE source of truth for hosts and caps on
 * Android: the Settings host dropdowns, the upload modal's host
 * list, the per-host cap pre-flight, and the gallery model's host
 * seeding all read from here. A host or cap change needs exactly
 * one edit — here — and the JS catalog is the place that edit
 * mirrors (a drift between the two is a bug, not a local choice).
 *
 * Deliberate Android deviations from the JS catalog, kept loud:
 * - TeraBox is offered for IMAGES in the upload modal (the JS
 *   catalog lists it as a video host only) — pre-existing Android
 *   behaviour, kept, not removed.
 * - The catalog's `assertVaultBlobHostSizes` is NOT ported: Android's
 *   vault legs select hosts (`vaultUploadLegs`) instead of asserting
 *   a selected set, so there is no call site for it.
 * - No native host (MTProto) exists on Android, so the native caps
 *   are documented constants that never raise a cap.
 */

/** ImgBB's per-image cap (documented): anything bigger is rejected server-side. */
const val IMGBB_MAX_BYTES: Long = 32L * 1024 * 1024

/** Bot API sendVideo cap — an mp4 over this is refused, not truncated. */
const val TELEGRAM_UPLOAD_MAX_BYTES: Long = 50L * 1024 * 1024

/** Bot API getFile read-back cap — a document over this uploads fine but can never be read back. */
const val TELEGRAM_GETFILE_MAX_BYTES: Long = 20L * 1024 * 1024

/** Native MTProto cap — Android has no native host, so this never applies here. */
const val TELEGRAM_NATIVE_MAX_BYTES: Long = 2000L * 1024 * 1024

/** The vault's Telegram ceiling — the same 20 MB getFile read-back gate. */
const val TELEGRAM_VAULT_MAX_BYTES: Long = TELEGRAM_GETFILE_MAX_BYTES

/** One host in the catalog — the JS service entry, minus the runtime uploader binding. */
data class ProviderService(
    val key: String,
    val label: String,
    val sourceLabel: String,
    val apiKeyFields: List<String> = emptyList(),
    /** video-only: rejects non-video uploads outright (Filemoon). */
    val videoOnly: Boolean = false,
    /** can store the encrypted vault `.bin` blob. */
    val vaultBlobHost: Boolean = false,
    /** can store 3D scene files (.spz + texture). */
    val threeDHost: Boolean = false,
    /** size ceiling for a regular video/document upload, or null when the host publishes none. */
    val videoMaxBytes: Long? = null,
    /** size ceiling for an mp4 sent as sendVideo (Telegram only). */
    val videoMp4MaxBytes: Long? = null,
    /** vault-blob ceiling over the Bot API (Telegram only). */
    val vaultMaxBytes: Long? = null,
    /** vault-blob ceiling with a native host (Telegram only). */
    val vaultNativeMaxBytes: Long? = null,
    /** label shown in the vault-blob picker when the host has a vault cap. */
    val vaultLabel: String? = null,
    /** label shown in the 3D picker when the host has a 3D cap note. */
    val threeDLabel: String? = null,
    /** true when the settings hold every key this host needs. */
    val isConfigured: (keyValue: (String) -> String?) -> Boolean = { false },
)

private fun hasText(value: String?): Boolean = !value.isNullOrBlank()

object ProviderCatalog {
    const val DEFAULT_IMAGE_SOURCE = "imgbb"
    const val DEFAULT_VIDEO_SOURCE = "filemoon"
    const val DEFAULT_3D_SOURCE = "udrop"
    const val DEFAULT_AUDIO_SOURCE = "udrop"
    const val DEFAULT_VAULT_BLOB_HOST = "udrop"

    val IMAGE_UPLOAD_SERVICES: List<ProviderService> = listOf(
        ProviderService(
            key = "pixvid",
            label = "Pixvid",
            sourceLabel = "Pixvid (Compressed Quality)",
            apiKeyFields = listOf("pixvidApiKey"),
            isConfigured = { get -> hasText(get("pixvidApiKey")) },
        ),
        ProviderService(
            key = "imgbb",
            label = "ImgBB",
            sourceLabel = "ImgBB (Original Quality)",
            apiKeyFields = listOf("imgbbApiKey"),
            isConfigured = { get -> hasText(get("imgbbApiKey")) },
        ),
        ProviderService(
            key = "telegram",
            label = "Telegram",
            sourceLabel = "Telegram (Byte-Faithful Document)",
            apiKeyFields = listOf("telegramBotToken", "telegramChannel"),
            isConfigured = { get -> hasText(get("telegramBotToken")) && hasText(get("telegramChannel")) },
        ),
    )

    val VIDEO_UPLOAD_SERVICES: List<ProviderService> = listOf(
        ProviderService(
            key = "filemoon",
            label = "Filemoon",
            sourceLabel = "Filemoon",
            apiKeyFields = listOf("filemoonApiKey"),
            videoOnly = true,
            isConfigured = { get -> hasText(get("filemoonApiKey")) },
        ),
        ProviderService(
            key = "udrop",
            label = "uDrop",
            sourceLabel = "uDrop",
            apiKeyFields = listOf("udropKey1", "udropKey2"),
            vaultBlobHost = true,
            threeDHost = true,
            isConfigured = { get -> hasText(get("udropKey1")) && hasText(get("udropKey2")) },
        ),
        ProviderService(
            key = "terabox",
            label = "TeraBox",
            sourceLabel = "TeraBox",
            apiKeyFields = listOf("teraboxCookie"),
            vaultBlobHost = true,
            threeDHost = true,
            // the cookie auto-reads from the browser session — always configured
            isConfigured = { true },
        ),
        ProviderService(
            key = "telegram",
            label = "Telegram",
            sourceLabel = "Telegram (mp4 Hotlink)",
            apiKeyFields = listOf("telegramBotToken", "telegramChannel"),
            vaultBlobHost = true,
            threeDHost = true,
            threeDLabel = "Telegram (≤ 20 MB docs)",
            vaultLabel = "Telegram (native MTProto over 20 MB)",
            vaultMaxBytes = TELEGRAM_VAULT_MAX_BYTES,
            vaultNativeMaxBytes = TELEGRAM_NATIVE_MAX_BYTES,
            videoMaxBytes = TELEGRAM_GETFILE_MAX_BYTES,
            videoMp4MaxBytes = TELEGRAM_UPLOAD_MAX_BYTES,
            isConfigured = { get -> hasText(get("telegramBotToken")) && hasText(get("telegramChannel")) },
        ),
    )

    /** audio rides the video hosts minus the video-only ones (Filemoon rejects audio). */
    val AUDIO_UPLOAD_SERVICES: List<ProviderService>
        get() = VIDEO_UPLOAD_SERVICES.filter { !it.videoOnly }

    /** hosts that can store 3D scene files. */
    val THREE_D_HOST_KEYS: List<String>
        get() = VIDEO_UPLOAD_SERVICES.filter { it.threeDHost }.map { it.key }

    /** hosts that can store the encrypted vault `.bin` blob. */
    val VAULT_BLOB_HOST_SERVICES: List<ProviderService>
        get() = VIDEO_UPLOAD_SERVICES.filter { it.vaultBlobHost }

    /** the image host list, default first — the extension's IMAGE_SOURCE_OPTIONS order. */
    val IMAGE_SOURCE_OPTIONS: List<Pair<String, String>>
        get() = IMAGE_UPLOAD_SERVICES.map { it.key to it.sourceLabel }.sortedWith(
            compareBy<Pair<String, String>> { if (it.first == DEFAULT_IMAGE_SOURCE) 0 else 1 }
                .thenBy { it.second },
        )

    /** the video host list, default first — the extension's VIDEO_SOURCE_OPTIONS order. */
    val VIDEO_SOURCE_OPTIONS: List<Pair<String, String>>
        get() = VIDEO_UPLOAD_SERVICES.map { it.key to it.sourceLabel }.sortedWith(
            compareBy<Pair<String, String>> { if (it.first == DEFAULT_VIDEO_SOURCE) 0 else 1 }
                .thenBy { it.second },
        )

    /** the 3D host list, default first — the extension's THREE_D_SOURCE_OPTIONS order. */
    val THREE_D_SOURCE_OPTIONS: List<Pair<String, String>>
        get() = VIDEO_UPLOAD_SERVICES.filter { it.threeDHost }
            .map { it.key to (it.threeDLabel ?: it.sourceLabel) }.sortedWith(
                compareBy<Pair<String, String>> { if (it.first == DEFAULT_3D_SOURCE) 0 else 1 }
                    .thenBy { it.second },
            )

    /**
     * The catalog entry for a host key, or null for an unknown host — never a throw.
     * Telegram exists in BOTH lists (image documents, video hotlink);
     * the video entry wins here because it is the one that carries
     * the caps — the label and the configured-check are the same
     * either way.
     */
    fun serviceForKey(key: String): ProviderService? {
        val lower = key.trim().lowercase()
        return (VIDEO_UPLOAD_SERVICES + IMAGE_UPLOAD_SERVICES)
            .firstOrNull { it.key == lower }
    }

    /** the vault-blob hosts, with the cap note in the label where the host has one. */
    fun vaultBlobHostOptions(): List<Pair<String, String>> =
        VAULT_BLOB_HOST_SERVICES.map { it.key to (it.vaultLabel ?: it.label) }

    /**
     * Normalize user-selected vault blob host keys into a valid,
     * non-empty list — the JS `normalizeVaultBlobHostKeys`, same rule:
     * unknown keys drop out, an empty selection falls back to the
     * default vault host.
     */
    fun normalizeVaultBlobHostKeys(selected: List<String>?): List<String> {
        val available = VAULT_BLOB_HOST_SERVICES.map { it.key }
        if (available.isEmpty()) return emptyList()
        val keys = (selected ?: emptyList())
            .map { it.trim().lowercase() }
            .filter { it in available }
        return keys.ifEmpty { listOf(DEFAULT_VAULT_BLOB_HOST) }
    }
}

/** the catalog key for an upload destination, or null when it has none. */
val UploadDestination.hostKey: String
    get() = when (this) {
        UploadDestination.TERABOX -> "terabox"
        UploadDestination.TELEGRAM -> "telegram"
        UploadDestination.IMGBB -> "imgbb"
        UploadDestination.PIXVID -> "pixvid"
        UploadDestination.FILEMOON -> "filemoon"
        UploadDestination.UDROP -> "udrop"
    }

/** the upload destination for a catalog key, or null for an unknown host. */
fun destinationForHostKey(key: String): UploadDestination? = when (key.trim().lowercase()) {
    "terabox" -> UploadDestination.TERABOX
    "telegram" -> UploadDestination.TELEGRAM
    "imgbb" -> UploadDestination.IMGBB
    "pixvid" -> UploadDestination.PIXVID
    "filemoon" -> UploadDestination.FILEMOON
    "udrop" -> UploadDestination.UDROP
    else -> null
}

/**
 * One host's size ceiling for this file, or null when the host
 * publishes none — the JS `describeHostUploadLimit`
 * (`packages/shared/hostUploadLimits.js`), same numbers, same rule:
 * Telegram is the only host whose cap depends on the file type (mp4
 * goes out as sendVideo, 50 MB; everything else as a document, 20 MB
 * read-back gate), and with a native host Telegram lifts to 2 GB.
 * ImgBB's 32 MB cap is the image cap. A host with no published cap is
 * UNCAPPED — the server's own rejection surfaces loudly instead of an
 * invented number.
 */
fun describeCatalogHostUploadLimit(
    hostKey: String,
    fileName: String = "",
    mimeType: String = "",
    hasNativeHost: Boolean = false,
): HostUploadLimit? {
    val key = hostKey.trim().lowercase()
    if (key == "imgbb") {
        return HostUploadLimit(
            hostKey = "imgbb",
            label = "ImgBB",
            maxBytes = IMGBB_MAX_BYTES,
            note = "ImgBB rejects images over 32 MB",
        )
    }
    val service = ProviderCatalog.serviceForKey(key) ?: return null
    val videoMax = service.videoMaxBytes ?: return null
    val asVideo = key == "telegram" && telegramUploadField(fileName, mimeType) == "video"
    val maxBytes = if (key == "telegram" && hasNativeHost) {
        TELEGRAM_NATIVE_MAX_BYTES
    } else if (asVideo) {
        service.videoMp4MaxBytes ?: videoMax
    } else {
        videoMax
    }
    return HostUploadLimit(
        hostKey = key,
        label = service.label,
        maxBytes = maxBytes,
        note = if (key == "telegram" && hasNativeHost) {
            "Native host MTProto upload enabled up to 2 GB"
        } else {
            "the Bot API reads files back through getFile, which stops at 20 MB; " +
                "mp4 videos are capped at 50 MB by sendVideo"
        },
    )
}
