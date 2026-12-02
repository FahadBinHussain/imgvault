package com.imgvault.app.data.trash

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.VaultBlobCopy
import com.imgvault.app.data.upload.parseVaultBlobCopies

/** the outcome of one Telegram `deleteMessage` call */
sealed interface TelegramDeleteOutcome {
    data object Deleted : TelegramDeleteOutcome
    data object AlreadyGone : TelegramDeleteOutcome
    data object CantDelete48h : TelegramDeleteOutcome
    data class Failed(val detail: String) : TelegramDeleteOutcome
}

/** the outcome of one TeraBox filemanager delete call */
sealed interface TeraBoxDeleteOutcome {
    data object Deleted : TeraBoxDeleteOutcome
    data object AlreadyGone : TeraBoxDeleteOutcome
    data class Failed(val errno: Int?, val detail: String) : TeraBoxDeleteOutcome
}

/**
 * What a permanent delete has to clean up for one item, and the pure
 * decisions around it — no network, no database, so the unit tests pin
 * them without a Neon row or a Telegram post.
 *
 * The rules mirror the extension (`storage.js:2684 permanentlyDeleteNeon`,
 * `background.js:2803 deleteVaultBlobFiles`, `background.js:2938
 * deleteTelegramPosts`):
 * - a vault item is re-vaulted on restore when it shows vault provenance
 *   (an encrypted blob, the `wasVaulted` flag, `vaultMode: hidden`, or a
 *   `vaultedAt` stamp) — the same four signals as `restoreFromTrashNeon`
 * - ImgBB delete must confirm or the row stays (fail-closed); Pixvid is
 *   best-effort and never blocks the row delete
 * - Filemoon / uDrop have no delete call in the trash flow on either side,
 *   so the user deletes those copies by hand — the plan says so LOUDLY
 *   instead of pretending they are gone
 * - TeraBox is the one place Android goes further than the extension: the
 *   extension's trash flow never calls `deleteTeraBoxFiles`, so a
 *   permanently-deleted gallery item silently orphans its TeraBox copy.
 *   Android deletes it when the path (or fs_id, or the dlink's fid) is
 *   known; when none of those is stored the plan warns and the row delete
 *   still goes ahead — trapping the row forever on an unlocatable file
 *   would be worse than a named warning
 * - a vault item uploaded to two hosts (1.0.46: TeraBox + Telegram)
 *   stores EVERY copy in `encryptedBlobHosts`, and the plan carries
 *   them all — the deleter removes each one, so the second copy never
 *   orphans. Rows written before the list existed fall back to the
 *   single primary-host fields.
 */
object TrashLogic {

    /** the four vault-provenance signals `restoreFromTrashNeon` checks */
    fun wasVaultItem(item: MediaItem): Boolean =
        item.encryptedBlobUrl.isNotEmpty() ||
            item.wasVaulted ||
            item.vaultMode == "hidden" ||
            item.vaultedAt.isNotEmpty()

    /** everything a permanent delete needs to know before it starts */
    data class HostPlan(
        /** the TeraBox path to delete, when the row stores one */
        val teraboxPath: String?,
        /** the TeraBox file id, when the row stores one */
        val teraboxFsId: String?,
        /** a stored TeraBox dlink — the fs_id hides in its `fid` param */
        val teraboxDlink: String?,
        /** channel message ids to delete (image + video copies, distinct) */
        val telegramMessageIds: List<String>,
        /** ImgBB delete URL — must confirm, or the row stays */
        val imgbbDeleteUrl: String?,
        /** Pixvid delete URL — best-effort, never blocks */
        val pixvidDeleteUrl: String?,
        /** copies the user must delete by hand (Filemoon / uDrop) */
        val manualWarnings: List<String>,
        /** the vault blob's host (`terabox` / `telegram` / `udrop`) */
        val vaultBlobHost: String?,
        /** the vault blob's TeraBox file id */
        val vaultBlobFsId: String?,
        /** the vault blob's Telegram message id */
        val vaultBlobMessageId: String?,
        /**
         * EVERY vault blob copy the row stores (1.0.46) — the deleter
         * removes each one. Empty for rows written before the copies
         * list existed; then the single-host fields above are the
         * fallback, so old rows still clean up their primary copy.
         */
        val vaultBlobCopies: List<VaultBlobCopy> = emptyList(),
    )

    fun hostPlan(item: MediaItem): HostPlan {
        val warnings = mutableListOf<String>()
        if (item.filemoonWatchUrl.isNotEmpty() || item.filemoonDirectUrl.isNotEmpty()) {
            warnings += "Filemoon copy — delete it by hand from the Filemoon dashboard; " +
                "the trash flow has no Filemoon delete call."
        }
        if (item.udropWatchUrl.isNotEmpty() || item.udropDirectUrl.isNotEmpty()) {
            warnings += "uDrop copy — delete it by hand from the uDrop dashboard; " +
                "the trash flow has no uDrop delete call."
        }
        val teraboxPath = item.teraboxPath.takeIf { it.isNotEmpty() }
        val teraboxFsId = item.teraboxFsId.takeIf { it.isNotEmpty() }
        val teraboxDlink = (item.videoHosts["terabox"]?.directUrl
            ?: item.imageHosts["terabox"]?.directUrl)
            .takeIf { !it.isNullOrEmpty() }
        val hasTeraBoxLink = teraboxPath != null || teraboxFsId != null || teraboxDlink != null ||
            item.videoHosts.containsKey("terabox") || item.imageHosts.containsKey("terabox")
        if (hasTeraBoxLink && teraboxPath == null && teraboxFsId == null && teraboxDlink == null) {
            warnings += "TeraBox copy — the stored links carry no path or file id, " +
                "so the app cannot find it to delete; check the TeraBox dashboard if it is still there."
        }
        val blobHost = when {
            item.vaultHosts.isNotEmpty() -> item.vaultHosts.first().lowercase()
            item.encryptedBlobUrl.isNotEmpty() -> "terabox"
            else -> null
        }
        val copies = parseVaultBlobCopies(item.extra)
        return HostPlan(
            teraboxPath = teraboxPath,
            teraboxFsId = teraboxFsId,
            teraboxDlink = teraboxDlink,
            telegramMessageIds = item.telegramMessageIds,
            imgbbDeleteUrl = item.imgbbDeleteUrl.takeIf { it.isNotEmpty() },
            pixvidDeleteUrl = item.pixvidDeleteUrl.takeIf { it.isNotEmpty() },
            manualWarnings = warnings,
            vaultBlobHost = blobHost,
            vaultBlobFsId = item.encryptedBlobFileId.takeIf { it.isNotEmpty() },
            vaultBlobMessageId = item.encryptedBlobMessageId.takeIf { it.isNotEmpty() },
            vaultBlobCopies = copies,
        )
    }

    /**
     * Map a Bot API `deleteMessage` error description to its outcome — the
     * same two strings the extension matches in `deleteTelegramPosts`:
     * "message to delete not found" is verifiable absence (release the
     * row), "message can't be deleted" is the 48h window (Android has no
     * native host to ask, so the caller throws and the row stays).
     */
    fun classifyTelegramDelete(description: String?): TelegramDeleteOutcome {
        val text = description.orEmpty()
        return when {
            Regex("message to delete not found", RegexOption.IGNORE_CASE).containsMatchIn(text) ->
                TelegramDeleteOutcome.AlreadyGone
            Regex("message can'?t be deleted", RegexOption.IGNORE_CASE).containsMatchIn(text) ->
                TelegramDeleteOutcome.CantDelete48h
            else -> TelegramDeleteOutcome.Failed(text.ifBlank { "unknown error" })
        }
    }

    /**
     * Map a filemanager delete errno — 0 deleted it, -9 means the path is
     * not there any more (already gone). Anything else is a failure the
     * caller must throw on, so the row stays.
     */
    fun classifyTeraBoxDelete(errno: Int?): TeraBoxDeleteOutcome = when (errno) {
        0 -> TeraBoxDeleteOutcome.Deleted
        -9 -> TeraBoxDeleteOutcome.AlreadyGone
        else -> TeraBoxDeleteOutcome.Failed(errno, "TeraBox filemanager delete errno=$errno")
    }
}
