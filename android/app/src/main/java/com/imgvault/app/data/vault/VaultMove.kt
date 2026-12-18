package com.imgvault.app.data.vault

import com.imgvault.app.core.neon.asBooleanOrFalse
import com.imgvault.app.core.neon.asJsonListOrEmpty
import com.imgvault.app.core.neon.asLongOrNull
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.terabox.TeraBoxUploadResult
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.ImgbbUploadResult
import com.imgvault.app.data.upload.buildVaultedExtraJson
import javax.crypto.SecretKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Move a gallery item INTO the vault and a vault item OUT of it — the pure
 * half. A port of the extension's `moveItemToVault` /
 * `restoreFromVault` (`nextgen-extension/src/background/background.js`)
 * + `storage.js` `moveToVault` / `restoreFromVault` / `deleteVaultItemNeon`.
 *
 * The extension's move-in, for media: download the source bytes, encrypt
 * + upload the IVG1 blob to the vault hosts, then update the row with the
 * vault markers + the encrypted payload and BLANK the plaintext host
 * columns (`pixvidUrl`, `imgbbUrl`, `filemoonWatchUrl`, `udropWatchUrl`,
 * `sourceImageUrl`, `imageHosts` / `videoHosts` null). The page title and
 * description ride along untouched — the payload builder never blanks
 * them for vaulted rows. For links there is no file to fetch: encrypt
 * the URL + title + preview metadata, blank the plaintext link fields,
 * upload nothing.
 *
 * The extension's move-out, for media: decrypt the blob, re-upload the
 * plaintext through the normal providers, then restore the plaintext
 * columns and CLEAR every vault key. For links: decrypt the metadata
 * envelope and write the plaintext link fields back, no re-upload.
 *
 * Android deviations, deliberate and loud:
 * - move-out re-uploads to TeraBox only (+ ImgBB for images when a key is
 *   configured). Filemoon / uDrop have no Android uploaders and Telegram
 *   restore would need a channel post — those copies are NOT recreated.
 *   The gallery item is playable / viewable again through TeraBox.
 * - move-in writes the OPAQUE file name into `file_name`, like Android's
 *   own vault inserts do (`insertVaultedItem`). The extension's move
 *   leaves the plaintext file name in the column; the vault UI reads the
 *   name from the decrypted metadata either way.
 * - the encrypted blob copies are NOT deleted on move-out, exactly like
 *   the extension's restore (it only invalidates its caches). The .bin
 *   files stay on their hosts — orphaned but recoverable — and the move
 *   logs that loudly instead of pretending they are gone.
 *
 * The vault must be UNLOCKED for either direction — a locked vault fails
 * loudly naming the lock, never a silent no-op. Moving a vault item to
 * trash un-vaults it first (extension rule) — that path already exists
 * (`GalleryRepository.deleteVaultItem`) and is unchanged here.
 *
 * Pure Kotlin — no network, no database — so the row shapes are pinned by
 * JVM unit tests (`VaultMoveTest`), not by a live vault move.
 */

private val json = Json { ignoreUnknownKeys = true }

/** the locked-vault failure — the same words the vault paths use everywhere */
fun requireVaultUnlocked(masterKey: SecretKey?): SecretKey =
    masterKey ?: throw ImgVaultException(
        "The vault is locked — unlock it to move items in or out of the vault.",
    )

/** the plaintext link the move-in encrypts — null when the item has no downloadable file */
fun moveInSourceUrl(item: MediaItem, preferredProvider: String): String? {
    if (item.isLink) return null
    return if (item.isVideo) {
        item.displayVideo(preferredProvider)?.url?.takeIf { it.isNotEmpty() }
    } else {
        item.displayImage(preferredProvider)?.url?.takeIf { it.isNotEmpty() }
    }
}

/**
 * The PLAINTEXT metadata a vaulted LINK encrypts — the extension's link
 * branch (`moveItemToVault`): the URL + title + preview metadata, no
 * blob, no vault-host selection, no source host. `isLink` stays on the
 * row — it is a flag, not content.
 */
fun buildVaultLinkMetadataJson(item: MediaItem): String = buildJsonObject {
    put("kind", "link")
    put("isLink", true)
    put("linkUrl", item.linkUrl)
    put("pageTitle", item.pageTitle)
    put("description", item.description)
    putJsonArray("tags") { for (tag in item.tags) add(JsonPrimitive(tag)) }
    put("faviconUrl", item.faviconUrl)
    put("linkPreviewImageUrl", item.linkPreviewImageUrl)
    // the row mapper never reads last_visited_at, so the move-in has no
    // value to carry — the metadata keeps the key as null, like the
    // extension's `lastVisitedAt || null`.
    put("lastVisitedAt", JsonNull)
    put("sourcePageUrl", item.sourcePageUrl)
}.toString()

/** host-link keys a move-in strips from `extra_metadata` (the columns are blanked in the same write) */
internal val MOVE_IN_STRIP_KEYS = listOf(
    "imageHosts", "videoHosts",
    "teraboxUrl", "teraboxWatchUrl", "teraboxDirectUrl", "teraboxFsId", "teraboxPath",
    "thumbnailUrl", "telegramFileId", "telegramMessageId",
    "pixvidUrl", "pixvidDeleteUrl", "imgbbUrl", "imgbbDeleteUrl", "imgbbThumbUrl",
    "filemoonWatchUrl", "filemoonDirectUrl", "udropWatchUrl", "udropDirectUrl",
    "sourceImageUrl", "exifMetadata",
)

/** every vault key a move-out clears — the extension's restore list, verbatim */
internal val VAULT_KEYS = listOf(
    "isVaulted", "wasVaulted", "vaultMode", "vaultedAt",
    "encryptedMetadata", "encryptedMimeType", "encryptedFileName",
    "encryptedBlobUrl", "encryptedBlobWatchUrl", "encryptedBlobFileId",
    "encryptedBlobMessageId", "encryptedBlobHosts", "encryptedBlobChunks",
    "vaultHost", "vaultHosts",
)

private fun stripKeysExpr(keys: List<String>): String =
    keys.joinToString(" - ") { "'$it'" }

/**
 * Move a MEDIA item into the vault: the row keeps its id, takes the opaque
 * file name + the encrypted container type, blanks the plaintext host
 * columns, and merges the vaulted extra (the extension's
 * `buildVaultedExtraJson` shape) over the stripped old extra.
 *
 * Returns the SQL + params ($1 id, $2 opaque file name, $3 vaulted extra
 * JSON). The caller also decrements the collection count by one — vaulted
 * items are excluded from their collection count.
 */
fun buildMoveInMediaUpdate(
    id: String,
    opaqueFileName: String,
    vaultedExtraJson: String,
): Pair<String, List<JsonElement>> {
    val sql = """
        update public.media_items
        set file_name = ${'$'}2,
            file_type = 'application/octet-stream',
            file_type_source = 'Encrypted vault item',
            source_image_url = '',
            pixvid_url = '', pixvid_delete_url = '',
            imgbb_url = '', imgbb_delete_url = '', imgbb_thumb_url = '',
            filemoon_watch_url = '', filemoon_direct_url = '',
            udrop_watch_url = '', udrop_direct_url = '',
            exif_metadata = null,
            extra_metadata = (coalesce(extra_metadata, '{}'::jsonb) - ${stripKeysExpr(MOVE_IN_STRIP_KEYS)}) || ${'$'}3::jsonb,
            updated_at = now()
        where id = ${'$'}1
    """.trimIndent()
    return sql to listOf(JsonPrimitive(id), JsonPrimitive(opaqueFileName), JsonPrimitive(vaultedExtraJson))
}

/**
 * Move a LINK item into the vault: no blob, no opaque name — the encrypted
 * link metadata (see [buildVaultLinkMetadataJson]) is merged over the
 * stripped extra and the plaintext link fields are blanked. `is_link`
 * stays on — it is a flag, not content.
 */
fun buildMoveInLinkUpdate(
    id: String,
    encryptedMetadata: String,
    vaultedAtIso: String,
): Pair<String, List<JsonElement>> {
    val extraJson = buildJsonObject {
        put("isVaulted", true)
        put("wasVaulted", false)
        put("vaultMode", "hidden")
        put("vaultedAt", vaultedAtIso)
        put("encryptedMetadata", encryptedMetadata)
    }.toString()
    val sql = """
        update public.media_items
        set page_title = '', description = '',
            link_url = '', link_url_canonical = '',
            link_preview_image_url = '', favicon_url = '',
            source_page_url = '',
            extra_metadata = (coalesce(extra_metadata, '{}'::jsonb) - ${stripKeysExpr(MOVE_IN_STRIP_KEYS)}) || ${'$'}2::jsonb,
            updated_at = now()
        where id = ${'$'}1
    """.trimIndent()
    return sql to listOf(JsonPrimitive(id), JsonPrimitive(extraJson))
}

/** the plaintext columns a move-out writes back, out of the decrypted metadata */
data class RestoredPlaintext(
    val fileName: String,
    val pageTitle: String,
    val description: String,
    val tags: List<String>,
    val fileType: String,
    val sourceImageUrl: String,
    val sourcePageUrl: String,
    val creationDate: String?,
    val width: Int?,
    val height: Int?,
    val durationSec: Double?,
    val isLink: Boolean,
    val linkUrl: String,
    val linkPreviewImageUrl: String,
    val faviconUrl: String,
    val lastVisitedAt: String?,
    /** EXIF object JSON text from inside the encryption, null when none was stored */
    val exifJson: String? = null,
)

/** the decrypted metadata JSON back into plaintext columns — the same keys `buildVaultMetadataJson` writes */
fun restoredPlaintextFromMetadata(meta: JsonObject): RestoredPlaintext {
    fun text(key: String): String = meta[key].asTextOrEmpty()
    val durationRaw = meta["duration"]
    val durationSec = durationRaw?.jsonPrimitive?.content?.toDoubleOrNull()
    return RestoredPlaintext(
        fileName = text("fileName").ifEmpty { text("originalFileName") },
        pageTitle = text("pageTitle"),
        description = text("description"),
        tags = meta["tags"].asJsonListOrEmpty(),
        fileType = text("fileType"),
        sourceImageUrl = text("sourceImageUrl"),
        sourcePageUrl = text("sourcePageUrl"),
        creationDate = text("creationDate").ifEmpty { null },
        width = meta["width"].asLongOrNull()?.toInt(),
        height = meta["height"].asLongOrNull()?.toInt(),
        durationSec = durationSec,
        isLink = meta["isLink"].asBooleanOrFalse() || meta["kind"].asTextOrEmpty() == "link",
        linkUrl = text("linkUrl"),
        linkPreviewImageUrl = text("linkPreviewImageUrl"),
        faviconUrl = text("faviconUrl"),
        lastVisitedAt = text("lastVisitedAt").ifEmpty { null },
        exifJson = (meta["exifMetadata"] as? JsonObject)
            ?.takeIf { it.isNotEmpty() }?.toString(),
    )
}

/**
 * The restored host links, nested where the grid looks
 * (`insertUploadedItem` shape): TeraBox under `imageHosts` / `videoHosts`
 * by kind, ImgBB under `imageHosts.imgbb`. A top-level terabox direct URL
 * alone is invisible to the grid — the nesting is the ONLY path it sees.
 */
fun buildRestoredHostExtra(
    isVideo: Boolean,
    terabox: TeraBoxUploadResult?,
    imgbb: ImgbbUploadResult?,
): String = buildJsonObject {
    if (terabox != null) {
        put("teraboxPath", terabox.path)
        put("teraboxFsId", terabox.fsId)
        put("teraboxDirectUrl", terabox.dlink)
        put("teraboxWatchUrl", "https://www.terabox.com/main?category=all&path=${terabox.path}")
        put("teraboxUrl", "https://www.terabox.com/main?category=all&path=${terabox.path}")
        val hostJson = buildJsonObject {
            put("url", "https://www.terabox.com/main?category=all&path=${terabox.path}")
            put("directUrl", terabox.dlink)
            put("thumbnailUrl", terabox.thumbUrl)
        }
        if (isVideo) putJsonObject("videoHosts") { put("terabox", hostJson) }
    }
    if (!isVideo) {
        // an image restored to both hosts keeps both entries
        val imageHosts = buildJsonObject {
            if (terabox != null) {
                put("terabox", buildJsonObject {
                    put("url", "https://www.terabox.com/main?category=all&path=${terabox.path}")
                    put("directUrl", terabox.dlink)
                    put("thumbnailUrl", terabox.thumbUrl)
                })
            }
            if (imgbb != null) {
                put("imgbb", buildJsonObject {
                    put("url", imgbb.url)
                    put("directUrl", imgbb.displayUrl)
                    put("deleteUrl", imgbb.deleteUrl)
                    put("thumbnailUrl", imgbb.thumbUrl)
                })
            }
        }
        if (imageHosts.isNotEmpty()) put("imageHosts", imageHosts)
    }
    if (imgbb != null && !isVideo) {
        put("imgbbUrl", imgbb.url)
        put("imgbbDeleteUrl", imgbb.deleteUrl)
        put("imgbbThumbUrl", imgbb.thumbUrl)
    }
}.toString()

/**
 * Move a vault item OUT: restore the plaintext columns from the decrypted
 * metadata, restore the tags column from the metadata's tag list, clear
 * every vault key from `extra_metadata`, and merge the restored host
 * links over it. The caller also deletes the stored preview row (the
 * item leaves the vault for good) and increments the collection count
 * by one.
 *
 * Params: $1 id, $2 file name, $3 page title, $4 description, $5 tags
 * (JSON array), $6 file type, $7 source image URL, $8 source page URL,
 * $9 creation date, $10 width, $11 height, $12 duration (text seconds),
 * $13 link URL, $14 link preview image URL, $15 favicon URL,
 * $16 last visited at, $17 restored host extra JSON.
 */
fun buildMoveOutUpdate(
    id: String,
    restored: RestoredPlaintext,
    restoredHostExtraJson: String,
): Pair<String, List<JsonElement>> {
    val sql = """
        update public.media_items
        set file_name = ${'$'}2,
            page_title = ${'$'}3,
            description = ${'$'}4,
            tags = coalesce((select array_agg(v) from jsonb_array_elements_text(${'$'}5::jsonb) v), '{}'::text[]),
            file_type = ${'$'}6,
            file_type_source = 'Vault restore',
            source_image_url = ${'$'}7,
            source_page_url = ${'$'}8,
            creation_date = ${'$'}9,
            width = ${'$'}10,
            height = ${'$'}11,
            duration = ${'$'}12,
            link_url = ${'$'}13,
            link_url_canonical = ${'$'}13,
            link_preview_image_url = ${'$'}14,
            favicon_url = ${'$'}15,
            last_visited_at = ${'$'}16,
            exif_metadata = ${'$'}18::jsonb,
            extra_metadata = (coalesce(extra_metadata, '{}'::jsonb) - ${stripKeysExpr(VAULT_KEYS)}) || ${'$'}17::jsonb,
            updated_at = now()
        where id = ${'$'}1
    """.trimIndent()
    val params: List<JsonElement> = listOf(
        JsonPrimitive(id),
        JsonPrimitive(restored.fileName),
        JsonPrimitive(restored.pageTitle),
        JsonPrimitive(restored.description),
        JsonArray(restored.tags.map { JsonPrimitive(it) }),
        JsonPrimitive(restored.fileType),
        JsonPrimitive(restored.sourceImageUrl),
        JsonPrimitive(restored.sourcePageUrl),
        restored.creationDate?.let { JsonPrimitive(it) } ?: JsonNull,
        restored.width?.let { JsonPrimitive(it) } ?: JsonNull,
        restored.height?.let { JsonPrimitive(it) } ?: JsonNull,
        restored.durationSec?.let { JsonPrimitive(it.toString()) } ?: JsonNull,
        JsonPrimitive(restored.linkUrl),
        JsonPrimitive(restored.linkPreviewImageUrl),
        JsonPrimitive(restored.faviconUrl),
        restored.lastVisitedAt?.let { JsonPrimitive(it) } ?: JsonNull,
        JsonPrimitive(restoredHostExtraJson),
        restored.exifJson?.let { JsonPrimitive(it) } ?: JsonNull,
    )
    return sql to params
}

/** parse the decrypted metadata text back into a JSON object — throws loudly on garbage, never a half-restored row */
fun parseDecryptedMetadata(plain: String): JsonObject =
    runCatching { json.parseToJsonElement(plain).jsonObject }.getOrElse { error ->
        throw ImgVaultException("The vault metadata could not be read: ${error.message}", error)
    }

/** the vaulted extra for a media move-in, from the encrypted payload — the same builder the upload path uses */
fun buildMoveInVaultedExtra(
    encryptedMetadata: String,
    encryptedMimeType: String,
    encryptedFileName: String,
    copies: List<com.imgvault.app.data.upload.VaultBlobCopy>,
    vaultedAtIso: String,
): String {
    val payload = com.imgvault.app.data.upload.buildVaultEncryptedPayload(
        copies = copies,
        encryptedMetadata = encryptedMetadata,
        encryptedMimeType = encryptedMimeType,
        encryptedFileName = encryptedFileName,
    )
    return buildVaultedExtraJson(payload, vaultedAtIso)
}
