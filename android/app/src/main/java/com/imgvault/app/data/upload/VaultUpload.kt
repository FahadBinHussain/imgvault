package com.imgvault.app.data.upload

import com.imgvault.app.core.neon.asJsonValue
import com.imgvault.app.core.neon.asTextOrEmpty
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Vault upload from the queue (1.0.46) — the pure half.
 *
 * The extension's upload modal asks two things the Android modal never
 * did: which host, and whether the file goes to the Secret Vault. The
 * vault path mirrors the extension's `uploadVaultedDirectly`
 * (GalleryPage.jsx) + `buildVaultEncryptedPayload` /
 * `buildVaultBlobCopy` (vaultUploadIntent.js / providerCatalog.js):
 * encrypt the file into an IVG1 blob, upload the opaque `.bin` to the
 * vault blob hosts, save the row with the ciphertext metadata. The
 * network + crypto live in [VaultUploadRunner]; everything here is pure
 * so the unit tests pin the shape without a vault key or a host.
 *
 * The Android legs differ from the extension's on purpose: the extension
 * defaults to uDrop and lets the user pick hosts — Android has NO
 * uDrop/Filemoon uploaders (P1 gap, never built), so the legs are fixed:
 * TeraBox always, Telegram only when a bot token + channel are set AND
 * the encrypted blob fits the Bot API `getFile` read-back cap (20 MB —
 * [TELEGRAM_VAULT_MAX_BYTES] in the catalog — a bigger Telegram copy
 * could be uploaded but never read back, so it is skipped, never
 * silently half-stored).
 */

/** One finished vault-blob host leg — the extension's `buildVaultBlobCopy` shape. */
data class VaultBlobCopy(
    val host: String,
    val encryptedBlobUrl: String,
    val encryptedBlobWatchUrl: String,
    val encryptedBlobFileId: String,
    val encryptedBlobMessageId: String = "",
)

/**
 * Which hosts take the encrypted blob: TeraBox always, Telegram only
 * when a token + channel are configured and the blob fits the 20 MB
 * read-back cap. A blob over the cap is TeraBox-only — never a Telegram
 * copy that can never be read back.
 */
fun vaultUploadLegs(hasTelegramToken: Boolean, encryptedBlobSizeBytes: Long): List<String> {
    val legs = mutableListOf("terabox")
    if (hasTelegramToken && encryptedBlobSizeBytes <= TELEGRAM_VAULT_MAX_BYTES) {
        legs += "telegram"
    }
    return legs
}

/**
 * One host leg's stored copy row. Mirrors the JS exactly: Telegram
 * serves bytes from its direct route, so it takes the direct URL;
 * every other host keeps the watch URL and regenerates a signed
 * download URL per read.
 */
fun buildVaultBlobCopy(
    host: String,
    watchUrl: String,
    directUrl: String,
    fileId: String,
    messageId: String = "",
): VaultBlobCopy {
    val key = host.lowercase()
    return VaultBlobCopy(
        host = key,
        encryptedBlobUrl = if (key == "telegram") directUrl else watchUrl,
        encryptedBlobWatchUrl = watchUrl,
        encryptedBlobFileId = fileId,
        encryptedBlobMessageId = messageId,
    )
}

/** The encrypted payload saved with the vault row — the JS shape. */
data class VaultEncryptedPayload(
    val encryptedBlobUrl: String,
    val encryptedBlobWatchUrl: String,
    val encryptedBlobFileId: String,
    val encryptedBlobMessageId: String,
    val encryptedBlobHosts: List<VaultBlobCopy>,
    val encryptedMetadata: String,
    val encryptedMimeType: String,
    val encryptedFileName: String,
    val vaultHost: String,
    val vaultHosts: List<String>,
)

/**
 * The FIRST copy is the primary (its URL / file id / message id are
 * mirrored top-level), every copy is listed in `encryptedBlobHosts`,
 * and `vaultHost` is the primary's host. No copies → the TeraBox
 * default, like the JS.
 */
fun buildVaultEncryptedPayload(
    copies: List<VaultBlobCopy>,
    encryptedMetadata: String,
    encryptedMimeType: String,
    encryptedFileName: String,
): VaultEncryptedPayload {
    val list = copies.filter { it.host.isNotBlank() }
    val primary = list.firstOrNull()
    return VaultEncryptedPayload(
        encryptedBlobUrl = primary?.encryptedBlobUrl.orEmpty(),
        encryptedBlobWatchUrl = primary?.encryptedBlobWatchUrl.orEmpty(),
        encryptedBlobFileId = primary?.encryptedBlobFileId.orEmpty(),
        encryptedBlobMessageId = primary?.encryptedBlobMessageId.orEmpty(),
        encryptedBlobHosts = list,
        encryptedMetadata = encryptedMetadata,
        encryptedMimeType = encryptedMimeType.ifBlank { "application/octet-stream" },
        encryptedFileName = encryptedFileName,
        vaultHost = primary?.host ?: "terabox",
        vaultHosts = list.map { it.host },
    )
}

/**
 * The PLAINTEXT metadata that gets encrypted — the extension's vault
 * metadata object. The vault UI decrypts this to show the real name,
 * kind, size and shape; the row itself keeps those columns blank.
 * Width / height / duration are null when unknown (the extension
 * writes nulls, not zeroes).
 */
fun buildVaultMetadataJson(
    kind: String,
    isVideo: Boolean,
    isAudio: Boolean = false,
    fileName: String,
    fileType: String,
    sourcePageUrl: String,
    creationDate: String?,
    width: Int?,
    height: Int?,
    durationSec: Double?,
    /** EXIF JSON text (parity #38) — inside the encryption, never a plaintext column */
    exifJson: String? = null,
    /** tags picked in the sheet (parity #8) — inside the encryption, like a move-in's */
    tags: List<String> = emptyList(),
): String = buildJsonObject {
    put("kind", kind)
    put("isVideo", isVideo)
    if (isAudio) put("isAudio", true)
    put("pageTitle", "")
    put("description", "")
    putJsonArray("tags") {
        for (tag in com.imgvault.app.data.normalizeEditTags(tags)) {
            add(JsonPrimitive(tag))
        }
    }
    put("fileName", fileName)
    put("fileType", fileType)
    put("originalFileName", fileName)
    put("sourceImageUrl", "")
    put("sourcePageUrl", sourcePageUrl)
    put("creationDate", creationDate)
    put("width", width)
    put("height", height)
    put("duration", durationSec)
    // EXIF rides inside the encrypted metadata (parity #38): a
    // vaulted row's exif_metadata column stays null, so GPS/camera
    // data never sits in Neon plaintext for a vault item. Move-out
    // writes it back to the column.
    if (!exifJson.isNullOrBlank()) {
        runCatching {
            put(
                "exifMetadata",
                kotlinx.serialization.json.Json.parseToJsonElement(exifJson),
            )
        }
    }
}.toString()

/**
 * The `extra_metadata` JSON for the vault row — the extension's
 * `saveVaultedUpload` shape: the vault markers plus the encrypted
 * payload. `teraboxFsId` / `teraboxPath` are deliberately NOT stored
 * here: the blob is located through `encryptedBlobFileId` (the
 * trash flow reads that as the vault fs_id), and storing them again
 * would make the gallery-copy deleter try to delete the same file a
 * second time.
 */
fun buildVaultedExtraJson(payload: VaultEncryptedPayload, vaultedAtIso: String): String =
    buildJsonObject {
        put("source", "android-share")
        put("isVaulted", true)
        put("wasVaulted", false)
        put("vaultMode", "hidden")
        put("vaultedAt", vaultedAtIso)
        put("encryptedMetadata", payload.encryptedMetadata)
        put("encryptedMimeType", payload.encryptedMimeType)
        put("encryptedFileName", payload.encryptedFileName)
        put("encryptedBlobUrl", payload.encryptedBlobUrl)
        put("encryptedBlobWatchUrl", payload.encryptedBlobWatchUrl)
        put("encryptedBlobFileId", payload.encryptedBlobFileId)
        if (payload.encryptedBlobMessageId.isNotEmpty()) {
            put("encryptedBlobMessageId", payload.encryptedBlobMessageId)
        }
        putJsonArray("encryptedBlobHosts") {
            for (copy in payload.encryptedBlobHosts) {
                add(
                    buildJsonObject {
                        put("host", copy.host)
                        put("encryptedBlobUrl", copy.encryptedBlobUrl)
                        put("encryptedBlobWatchUrl", copy.encryptedBlobWatchUrl)
                        put("encryptedBlobFileId", copy.encryptedBlobFileId)
                        if (copy.encryptedBlobMessageId.isNotEmpty()) {
                            put("encryptedBlobMessageId", copy.encryptedBlobMessageId)
                        }
                    },
                )
            }
        }
        put("vaultHost", payload.vaultHost)
        putJsonArray("vaultHosts") {
            for (host in payload.vaultHosts) add(JsonPrimitive(host))
        }
    }.toString()

/**
 * The stored copy rows back out of a row's `extra_metadata` — the
 * trash flow deletes EVERY copy, not just the primary, so a vault item
 * uploaded to two hosts never orphans the second one. Entries with no
 * host are skipped; a cell that is not JSON reads as empty, never
 * throws (the Neon text rule).
 */
fun parseVaultBlobCopies(extra: JsonObject): List<VaultBlobCopy> {
    val array = extra["encryptedBlobHosts"].asJsonValue() as? JsonArray ?: return emptyList()
    return array.mapNotNull { cell ->
        val obj = cell as? JsonObject ?: return@mapNotNull null
        val host = obj["host"].asTextOrEmpty().trim().lowercase()
        if (host.isEmpty()) return@mapNotNull null
        VaultBlobCopy(
            host = host,
            encryptedBlobUrl = obj["encryptedBlobUrl"].asTextOrEmpty(),
            encryptedBlobWatchUrl = obj["encryptedBlobWatchUrl"].asTextOrEmpty(),
            encryptedBlobFileId = obj["encryptedBlobFileId"].asTextOrEmpty(),
            encryptedBlobMessageId = obj["encryptedBlobMessageId"].asTextOrEmpty(),
        )
    }
}
