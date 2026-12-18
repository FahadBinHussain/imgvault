package com.imgvault.app.data.upload

import android.content.Context
import android.util.Log
import com.imgvault.app.core.ServiceLocator
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Extract one shared link into file(s) and leave them QUEUED — the
 * modal asks where each goes. Starts NO upload.
 *
 * (1.0.59: extraction runs ONLY from the upload modal's Upload tap,
 * after the user picks the destination — never at share time. Before
 * 1.0.59 MainActivity ran this the moment a link was shared, so a
 * 37 MB reel downloaded before the user had picked anything. The
 * function itself is unchanged from that version, except the
 * CancellationException arm: a cancelled extraction puts the row back
 * to QUEUED instead of FAILED, so the pick can run again.)
 *
 * A photo post can yield several images: the first fills the link
 * row, the rest become their own rows.
 */
/**
 * Kind default after extraction. Images behave like videos now
 * (user bug, 1.0.78): TeraBox, not ImgBB. Audio keeps the
 * extension's song default.
 */
fun extractedDefaultDestination(fileName: String): UploadDestination =
    if (isAudioFileName(fileName)) UploadDestination.UDROP else UploadDestination.TERABOX

/**
 * A multi-file extraction is one batch. A shared link row starts
 * with no batch id, so mint one when several files land — without
 * it the queue sheet only started the first image and the rest
 * waited for manual taps (user bug, 1.0.78).
 */
fun extractionBatchId(
    existingBatchId: String,
    fileCount: Int,
    mint: () -> String = { UUID.randomUUID().toString() },
): String = when {
    existingBatchId.isNotEmpty() -> existingBatchId
    fileCount > 1 -> mint()
    else -> ""
}

/** every queued row the one Upload tap must start after extraction */
fun extractedBatchRows(rows: List<QueuedUpload>, ready: QueuedUpload): List<QueuedUpload> {
    if (ready.batchId.isEmpty()) return listOf(ready)
    val batch = rows.filter {
        it.batchId == ready.batchId && it.status == UploadStatus.QUEUED
    }
    return if (batch.any { it.id == ready.id }) batch else listOf(ready) + batch
}

suspend fun extractLinkShare(context: Context, item: QueuedUpload) {
    val queue = ServiceLocator.uploadQueue
    val now = System.currentTimeMillis()
    val extracting = item.copy(
        status = UploadStatus.EXTRACTING,
        error = "",
        workRequestedAtMs = now,
        startedAtMs = now,
        heartbeatAtMs = now,
        attemptCount = item.attemptCount + 1,
    )
    queue.update(extracting)
    ServiceLocator.uploadLogStore.appendQuietly(
        uploadLogEntry(extracting, UploadLogStatus.STARTED, "Link extraction started.", nowMs = now),
    )
    try {
        val files = LinkMediaExtractor(context, ServiceLocator.http).extract(item)
        // The user may have deleted the row mid-extraction — then
        // there is nothing to upload and no row to resurrect.
        val ready = queue.get(item.id) ?: run { files.forEach { it.delete() }; return }
        val first = files.first()
        val batchId = extractionBatchId(ready.batchId, files.size)
        val firstReady = completeLinkExtraction(
            ready.copy(batchId = batchId),
            first,
            // audio keeps its audio mime (1.0.69) — videoMimeForFile
            // would call an mp3 video/mp4 and mis-kind the row
            mimeType = mimeForExtractedFile(first.name),
            defaultDestination = extractedDefaultDestination(first.name),
        )
        queue.update(firstReady)
        for (extra in files.drop(1)) {
            queue.addDownloadedFile(
                extra,
                item.sourceApp,
                item.sourceText,
                mimeForExtractedFile(extra.name),
                ready.effectiveDestinations.firstOrNull()
                    ?: extractedDefaultDestination(extra.name),
                // extra files inherit the sheet's collection/tag pick
                // (parity #8) — it was stored on the row before the
                // download started, so `ready` carries it
                collectionId = ready.collectionId,
                collectionName = ready.collectionName,
                tags = ready.tags,
                destinations = ready.effectiveDestinations
                    .ifEmpty { listOf(extractedDefaultDestination(extra.name)) },
                batchId = batchId,
            )
        }
        ServiceLocator.uploadLogStore.appendQuietly(
            uploadLogEntry(
                ready,
                UploadLogStatus.INFO,
                "Link extraction finished: ${files.size} file(s) ready to upload.",
            ),
        )
        Log.d(
            "ImgVault",
            "link share: ${files.size} file(s) extracted, waiting in the queue for the user to pick a destination",
        )
    } catch (e: CancellationException) {
        // Cancelled (the Activity went away) — not a failure: put the
        // row back to QUEUED so the pick can run again, then propagate.
        // The reset runs NonCancellable, or the cancelled coroutine
        // would throw again before the row is restored.
        withContext(NonCancellable) {
            val current = queue.get(item.id)
            if (current != null) queue.update(current.copy(status = UploadStatus.QUEUED, error = ""))
        }
        throw e
    } catch (e: Exception) {
        val message = e.message ?: e::class.java.simpleName
        Log.w("ImgVault", "link share: extraction failed: $message")
        val current = queue.get(item.id) ?: return
        val failed = current.copy(
            status = UploadStatus.FAILED,
            error = message,
            heartbeatAtMs = System.currentTimeMillis(),
        )
        queue.update(failed)
        ServiceLocator.uploadLogStore.appendQuietly(
            uploadLogEntry(failed, UploadLogStatus.FAILED, "Link extraction failed: $message"),
        )
        ServiceLocator.uploadNotifier.notifyFailure(
            failed.id,
            failed.title.ifBlank { failed.fileName },
            uploadLogHosts(failed),
            "Link extraction failed: $message",
        )
    }
}
