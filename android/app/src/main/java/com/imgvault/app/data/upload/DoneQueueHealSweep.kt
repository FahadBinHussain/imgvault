package com.imgvault.app.data.upload

import android.util.Log
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import com.imgvault.app.data.resolve.ResolveBucket
import com.imgvault.app.data.resolve.ResolveHostFile
import com.imgvault.app.data.resolve.ResolveRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * DONE-queue verification sweep (1.0.104) — the retroactive half
 * of the 1.0.103 invariant. A DONE row cannot be retried (payload
 * dropped on success), so an existing successful-but-invisible
 * item must heal itself: on app launch and Queue open, every DONE
 * row is verified against fresh gallery rows. Healthy and
 * settled-after-DONE rows are untouched. An unhealthy row heals
 * from the host listing — the orphan copy (incl. the `(1)` rename
 * variant) becomes a visible gallery row under the queue row's
 * metadata through the verified insert, the old trashed
 * wrong-content row untouched — and the queue result names the
 * heal. When no heal is provable (no host file found, ambiguous
 * candidates, unlistable host), the row flips from false success
 * to a loud needs-attention FAILED with a Repair action
 * (re-download from the stored shared link). A listing or gallery
 * read failure (offline, dead cookie) flips nothing — the sweep
 * retries next launch instead of manufacturing failures.
 *
 * Idempotent: heal ids are deterministic (queue id + host file),
 * a healed row verifies HEALTHY on the next sweep, and the sweep
 * itself is mutex-serialized + throttled.
 */
class DoneQueueHealSweep(
    private val queue: UploadQueue,
    private val gallery: GalleryRepository,
    private val resolve: ResolveRepository,
    private val logStore: UploadLogStore? = null,
) {
    private val tag = "ImgVault"
    private val mutex = Mutex()
    private var lastSweepMs = 0L

    /** hosts whose files can be enumerated for an orphan heal */
    private val listable = setOf(
        UploadDestination.TERABOX,
        UploadDestination.UDROP,
        UploadDestination.FILEMOON,
        UploadDestination.TELEGRAM,
    )

    suspend fun sweep(force: Boolean = false) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            if (!force && now - lastSweepMs < THROTTLE_MS) return
            lastSweepMs = now
            runCatching { sweepLocked() }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    // offline / unconfigured Neon at launch: flip
                    // nothing, retry next launch — never manufacture
                    // needs-attention rows from a failed read
                    Log.w(tag, "DONE heal sweep could not run: ${error.message}")
                }
        }
    }

    private suspend fun sweepLocked() {
        val done = queue.list().filter { it.status == UploadStatus.DONE }
        if (done.isEmpty()) return
        val rows = gallery.loadResolveRows()
        val unhealthy = done.mapNotNull { item ->
            val verdict = judgeDoneQueueItem(item, rows)
            if (verdict.health == DoneQueueHealth.UNHEALTHY) item to verdict else null
        }
        if (unhealthy.isEmpty()) return
        Log.w(
            tag,
            "DONE heal sweep: ${unhealthy.size} of ${done.size} DONE " +
                "row(s) have no visible gallery item — healing",
        )
        // one host listing per needed destination, shared by rows;
        // a failed listing is remembered as failed, never as empty
        val orphansByHost = mutableMapOf<UploadDestination, List<ResolveHostFile>?>()
        suspend fun orphansFor(
            destination: UploadDestination,
        ): List<ResolveHostFile>? {
            if (destination in orphansByHost) return orphansByHost[destination]
            val orphans = if (destination !in listable) {
                null
            } else {
                runCatching {
                    resolve.check(destination).result.entries
                        .filter { it.bucket == ResolveBucket.ORPHAN }
                        .mapNotNull { it.file }
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    Log.w(
                        tag,
                        "DONE heal sweep: ${destination.hostKey} listing " +
                            "failed (${error.message}) — rows on it stay DONE " +
                            "until a listing succeeds",
                    )
                }.getOrNull()
            }
            orphansByHost[destination] = orphans
            return orphans
        }

        var healedAny = false
        for ((item, verdict) in unhealthy) {
            // the row may have been removed / restarted meanwhile
            val current = queue.get(item.id) ?: continue
            if (current.status != UploadStatus.DONE) continue
            val outcome = healOne(current, verdict, rows) { orphansFor(it) }
            when (outcome) {
                is HealOutcome.Healed -> {
                    healedAny = true
                    queue.update(
                        current.copy(
                            warning = listOf(current.warning, outcome.note)
                                .filter { it.isNotBlank() }
                                .joinToString(" · "),
                            landedGalleryId = outcome.galleryId,
                            heartbeatAtMs = System.currentTimeMillis(),
                        ),
                    )
                    logStore?.appendQuietly(
                        uploadLogEntry(
                            current, UploadLogStatus.WARNING, outcome.note,
                        ),
                    )
                    Log.i(tag, "DONE heal sweep: healed ${current.fileName}")
                }
                is HealOutcome.NeedsAttention -> {
                    queue.update(
                        current.copy(
                            status = UploadStatus.FAILED,
                            error = outcome.error,
                            needsRepair = true,
                            heartbeatAtMs = System.currentTimeMillis(),
                        ),
                    )
                    logStore?.appendQuietly(
                        uploadLogEntry(
                            current, UploadLogStatus.FAILED, outcome.error,
                        ),
                    )
                    Log.w(
                        tag,
                        "DONE heal sweep: ${current.fileName} flipped to " +
                            "needs-attention",
                    )
                }
                HealOutcome.Deferred -> Unit
            }
        }
        if (healedAny) {
            // land healed rows in the grid cache now, like an upload
            runCatching {
                gallery.syncGallery(
                    com.imgvault.app.core.ServiceLocator.galleryCache,
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Log.w(tag, "DONE heal sweep: gallery cache sync failed: ${error.message}")
            }
        }
    }

    private sealed interface HealOutcome {
        data class Healed(val galleryId: String, val note: String) : HealOutcome
        data class NeedsAttention(val error: String) : HealOutcome

        /** listing unavailable — leave DONE, retry next sweep */
        data object Deferred : HealOutcome
    }

    private suspend fun healOne(
        item: QueuedUpload,
        verdict: DoneQueueVerdict,
        rows: List<MediaItem>,
        orphansFor: suspend (UploadDestination) -> List<ResolveHostFile>?,
    ): HealOutcome {
        val destinations = item.effectiveDestinations
        val listableDestinations = destinations.filter { it in listable }
        val candidates = mutableListOf<ResolveHostFile>()
        var listingFailed = false
        for (destination in listableDestinations) {
            val orphans = orphansFor(destination)
            if (orphans == null) {
                listingFailed = true
            } else {
                candidates += doneHealCandidates(item, orphans)
            }
        }
        val distinct = candidates.distinctBy { it.key }
        if (distinct.size == 1) {
            val file = distinct.single()
            return runCatching {
                val row = resolve.addHostFileToGallery(
                    file = file,
                    id = doneHealRowId(item, file),
                    title = item.title.ifBlank {
                        item.fileName.substringBeforeLast('.')
                    },
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    sizeBytes = file.sizeBytes ?: item.sizeBytes,
                    sourcePageUrl = extractFirstUrl(item.sourceText).orEmpty(),
                    collectionId = item.collectionId.ifBlank { null },
                    tags = item.tags,
                )
                HealOutcome.Healed(row.id, doneHealNote(file))
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                HealOutcome.NeedsAttention(
                    doneNeedsAttentionError(
                        item,
                        verdict.reason,
                        "The uploaded ${file.hostKey} copy " +
                            "(\"${file.displayName}\") was found, but " +
                            "creating its gallery row failed: " +
                            "${error.message ?: error::class.java.simpleName}.",
                    ),
                )
            }
        }
        if (distinct.size > 1) {
            return HealOutcome.NeedsAttention(
                doneNeedsAttentionError(
                    item,
                    verdict.reason,
                    "${distinct.size} host files match this upload " +
                        "(${distinct.joinToString(", ") { "\"${it.displayName}\"" }}), " +
                        "so none was picked automatically — add the right " +
                        "one from Resolve orphans, or repair below.",
                ),
            )
        }
        // no orphan candidate: the exact-path case — the upload
        // landed on the path the trashed-before-DONE row references
        // (overwrite), so no orphan exists. Timing proves intent:
        // trash before DONE + a TeraBox copy on that row = the
        // uploaded content is that file; heal a second visible row
        // from it, trashed row untouched.
        val related = verdict.relatedRow
        if (related != null &&
            UploadDestination.TERABOX in destinations &&
            related.deletedAt.isNotEmpty() &&
            related.teraboxPath.isNotBlank() &&
            item.heartbeatAtMs > 0 &&
            (deletedAtMs(related.deletedAt) ?: Long.MAX_VALUE) < item.heartbeatAtMs
        ) {
            val file = ResolveHostFile(
                destination = UploadDestination.TERABOX,
                id = related.teraboxFsId,
                name = related.teraboxPath.substringAfterLast('/'),
                sizeBytes = item.sizeBytes.takeIf { it > 0 },
                path = related.teraboxPath,
                folder = "/",
            )
            return runCatching {
                val row = resolve.addHostFileToGallery(
                    file = file,
                    id = doneHealRowId(item, file),
                    title = item.title.ifBlank {
                        item.fileName.substringBeforeLast('.')
                    },
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    sizeBytes = item.sizeBytes,
                    sourcePageUrl = extractFirstUrl(item.sourceText).orEmpty(),
                    collectionId = item.collectionId.ifBlank { null },
                    tags = item.tags,
                    requireUnreferenced = false,
                )
                HealOutcome.Healed(row.id, doneHealNote(file))
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                HealOutcome.NeedsAttention(
                    doneNeedsAttentionError(
                        item,
                        verdict.reason,
                        "The uploaded TeraBox copy at the earlier item's " +
                            "path could not be added to the gallery: " +
                            "${error.message ?: error::class.java.simpleName}.",
                    ),
                )
            }
        }
        if (listingFailed) return HealOutcome.Deferred
        val unlistable = destinations.filter { it !in listable }
        val detail = if (unlistable.isNotEmpty() && listableDestinations.isEmpty()) {
            "Its host (${unlistable.joinToString(", ") { hostLabel(it.hostKey) }}) " +
                "cannot be listed from the app, so the uploaded copy " +
                "cannot be found automatically."
        } else {
            "No matching file was found on " +
                destinations.joinToString(", ") { hostLabel(it.hostKey) } +
                " (checked the uploaded filename and its (1) rename " +
                "variants at the uploaded size)."
        }
        return HealOutcome.NeedsAttention(
            doneNeedsAttentionError(item, verdict.reason, detail),
        )
    }

    private companion object {
        const val THROTTLE_MS = 60_000L
    }
}
