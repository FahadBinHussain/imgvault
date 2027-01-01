package com.imgvault.app.data

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.UploadedHostCopy
import com.imgvault.app.data.upload.hostKey
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Upload landing, pure half (1.0.103).
 *
 * THE INVARIANT: an upload may only report success when a VISIBLE
 * gallery row exists carrying the UPLOADED content identity — same
 * sha256 (when known), same file_size, not trashed, not vaulted,
 * and at least one landed host copy's identity stored on the row.
 *
 * The defect this closes: a retry whose file had DIFFERENT correct
 * content under the same queue id / filename merged into the earlier
 * attempt's trashed wrong-content row (1.0.101 upsert), success was
 * reported, and the gallery showed nothing the user recognised.
 * Identity is content, not the queue id: a different non-blank hash
 * never touches the old row — it lands as its own deterministic
 * content-addressed row, and the old (trashed, wrong) row stays
 * exactly as it was. After the insert the row is re-read and
 * verified against the invariant; a mismatch repairs ONCE into a
 * fresh content-addressed row, and a second mismatch fails loudly.
 * Success is never reported on an unverified row.
 */

/** the identity columns of a row already sitting under an insert id */
data class ExistingRowIdentity(
    val sha256: String = "",
    val fileSize: Long? = null,
    val deletedAt: String = "",
    val isVaulted: Boolean = false,
)

fun MediaItem.existingIdentity(): ExistingRowIdentity = ExistingRowIdentity(
    sha256 = sha256,
    fileSize = fileSize,
    deletedAt = deletedAt,
    isVaulted = isVaulted,
)

/**
 * May the uploaded content land on the row that already holds
 * [existingSha256]? Same hash, or either side blank (identity
 * unknown — nothing proves a conflict), may upsert in place. Two
 * different non-blank hashes are two different contents and must
 * never share a row.
 */
fun hashesCompatible(existingSha256: String, uploadedSha256: String): Boolean {
    val existing = existingSha256.trim()
    val uploaded = uploadedSha256.trim()
    return existing.isEmpty() || uploaded.isEmpty() ||
        existing.equals(uploaded, ignoreCase = true)
}

/** sha256 hex of [seed] — deterministic id material, never a secret */
fun landingSeedHash(seed: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(seed.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * The deterministic content-addressed id for different content
 * under a reused queue id: `<id>-<first 12 of sha256>`. A blank
 * uploaded hash has no content address, so [fallbackSeed] (host
 * identities + size + name) is hashed instead — the repair path
 * uses that, still deterministic for the same landed copies.
 */
fun contentAddressedInsertId(
    id: String,
    uploadedSha256: String,
    fallbackSeed: String = "",
): String {
    val hash = uploadedSha256.trim().lowercase()
    val suffix = if (hash.isNotEmpty()) {
        hash.take(12)
    } else {
        landingSeedHash(fallbackSeed.ifBlank { id }).take(12)
    }
    return "$id-$suffix"
}

/**
 * Candidate ids for one landing, in order: the requested id, the
 * content-addressed id, then the full-hash id (the 12-char prefix
 * row itself holding different content — a prefix collision or a
 * hand-edited row — must not be overwritten either). Duplicates
 * collapse; a blank hash yields only the requested id.
 */
fun insertIdCandidates(
    requestedId: String,
    uploadedSha256: String,
    fallbackSeed: String = "",
): List<String> {
    val hash = uploadedSha256.trim().lowercase()
    if (hash.isEmpty() && fallbackSeed.isBlank()) return listOf(requestedId)
    val candidates = mutableListOf(requestedId)
    candidates += contentAddressedInsertId(requestedId, uploadedSha256, fallbackSeed)
    if (hash.length > 12) candidates += "$requestedId-$hash"
    return candidates.distinct()
}

/**
 * Pick the first candidate whose existing row (null = no row) may
 * carry the uploaded content. Null when every candidate holds
 * different content — the caller fails loudly instead of
 * overwriting any of them.
 */
fun chooseInsertId(
    candidates: List<String>,
    uploadedSha256: String,
    existingShaById: Map<String, String?>,
): String? = candidates.firstOrNull { candidate ->
    val existingSha = existingShaById[candidate]
    existingSha == null || hashesCompatible(existingSha, uploadedSha256)
}

/**
 * The fresh id for the one auto-repair after a verification
 * mismatch. It must differ from the id that just failed
 * verification — repairing into the same row would re-verify the
 * same broken state — so when the content address IS the failed
 * id, a seed hash is appended instead.
 */
fun repairInsertId(
    failedId: String,
    uploadedSha256: String,
    fallbackSeed: String,
): String {
    val contentAddressed = contentAddressedInsertId(
        failedId, uploadedSha256, fallbackSeed,
    )
    if (contentAddressed != failedId) return contentAddressed
    return "$failedId-repair-${landingSeedHash("$failedId|$fallbackSeed").take(12)}"
}

/**
 * Candidate ids for the one repair, in order: the repair id, the
 * full-hash id (when the failed row was the requested id and the
 * 12-char row holds different content), then a seed-hashed repair
 * id. Every candidate differs from the failed id, and the caller
 * picks the first whose existing row may carry this content.
 */
fun repairIdCandidates(
    failedId: String,
    uploadedSha256: String,
    fallbackSeed: String,
): List<String> {
    val hash = uploadedSha256.trim().lowercase()
    val candidates = mutableListOf(
        repairInsertId(failedId, uploadedSha256, fallbackSeed),
    )
    if (hash.length > 12) candidates += "$failedId-$hash"
    candidates += "$failedId-repair-" +
        landingSeedHash("$failedId|$fallbackSeed|repair").take(12)
    return candidates.distinct().filter { it != failedId }
}

/**
 * Every identity string one landed host copy carries: TeraBox
 * path/fsId, Telegram file/message id, ImgBB/Pixvid/Filemoon/uDrop
 * url/id — whichever fields that host filled. Scene part ids ride
 * along. Blank and zero identities never count.
 */
fun hostCopyIdentities(copy: UploadedHostCopy): Set<String> = buildSet {
    // named addIdentity, never add: a local `add` shadows the set's
    // own add inside itself and recurses to StackOverflow (CI, 1.0.103)
    fun addIdentity(value: String) {
        val clean = value.trim()
        if (clean.isNotEmpty()) add(clean)
    }
    addIdentity(copy.url)
    addIdentity(copy.watchUrl)
    addIdentity(copy.directUrl)
    addIdentity(copy.displayUrl)
    addIdentity(copy.deleteUrl)
    addIdentity(copy.fileId)
    if (copy.messageId != 0L) addIdentity(copy.messageId.toString())
    addIdentity(copy.teraboxPath)
    addIdentity(copy.teraboxFsId)
    addIdentity(copy.sceneSpzUrl)
    addIdentity(copy.sceneTextureUrl)
    addIdentity(copy.sceneSpzFileId)
    if (copy.sceneSpzMessageId != 0L) addIdentity(copy.sceneSpzMessageId.toString())
    addIdentity(copy.sceneTextureFileId)
    if (copy.sceneTextureMessageId != 0L) {
        addIdentity(copy.sceneTextureMessageId.toString())
    }
}

/** every primitive value stored anywhere in [element], as text */
private fun collectIdentityValues(element: JsonElement?, into: MutableSet<String>) {
    when (element) {
        is JsonObject -> element.values.forEach { collectIdentityValues(it, into) }
        is JsonArray -> element.forEach { collectIdentityValues(it, into) }
        is JsonPrimitive -> {
            val text = element.content.trim()
            if (text.isNotEmpty() && text != "null") into += text
        }
        else -> Unit
    }
}

/**
 * Every identity value the stored row carries — host columns plus
 * everything nested in extra_metadata (top-level aliases and the
 * imageHosts/videoHosts entries), so a copy is recognised wherever
 * its host shape stored it.
 */
fun rowIdentityValues(item: MediaItem): Set<String> = buildSet {
    listOf(
        item.pixvidUrl, item.pixvidDeleteUrl,
        item.imgbbUrl, item.imgbbDeleteUrl, item.imgbbThumbUrl,
        item.filemoonWatchUrl, item.filemoonDirectUrl,
        item.udropWatchUrl, item.udropDirectUrl,
        item.spzUrl, item.textureUrl,
        item.teraboxPath, item.teraboxFsId,
    ).forEach { value ->
        val clean = value.trim()
        if (clean.isNotEmpty()) add(clean)
    }
    item.telegramMessageIds.forEach { add(it) }
    collectIdentityValues(item.extra, this)
}

/**
 * Verify a re-read row against the invariant. Returns the named
 * mismatches; empty means the row is visible and carries the
 * uploaded content. [copies] is every landed host copy — at least
 * one copy's identity must be present on the row.
 */
fun landedRowMismatches(
    row: MediaItem?,
    expectedId: String,
    uploadedSha256: String,
    uploadedSizeBytes: Long,
    copies: List<UploadedHostCopy>,
): List<String> {
    if (row == null) {
        return listOf("gallery row $expectedId does not exist after the insert")
    }
    val mismatches = mutableListOf<String>()
    if (row.deletedAt.isNotEmpty()) {
        mismatches += "gallery row ${row.id} is in trash (deleted_at is set), " +
            "so the gallery cannot show it"
    }
    if (row.isVaulted) {
        mismatches += "gallery row ${row.id} is vaulted, so the gallery cannot show it"
    }
    val uploadedHash = uploadedSha256.trim()
    if (uploadedHash.isNotEmpty() &&
        !row.sha256.trim().equals(uploadedHash, ignoreCase = true)
    ) {
        mismatches += "sha256 mismatch on gallery row ${row.id} " +
            "(row ${row.sha256.trim().ifBlank { "blank" }.take(12)}, " +
            "uploaded ${uploadedHash.take(12)})"
    }
    if (row.fileSize == null || row.fileSize != uploadedSizeBytes) {
        mismatches += "file_size mismatch on gallery row ${row.id} " +
            "(row ${row.fileSize?.toString() ?: "null"}, uploaded $uploadedSizeBytes)"
    }
    val copyIdentities = copies.flatMap { hostCopyIdentities(it) }.toSet()
    if (copies.isEmpty() || copyIdentities.isEmpty()) {
        mismatches += "no landed host copy identity was supplied to verify " +
            "gallery row ${row.id} against"
    } else if (copyIdentities.none { it in rowIdentityValues(row) }) {
        mismatches += "no landed host copy identity " +
            "(${copies.joinToString(", ") { it.hostKey }}) is stored on " +
            "gallery row ${row.id}"
    }
    return mismatches
}
