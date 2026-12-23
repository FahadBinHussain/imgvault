package com.imgvault.app.data.upload

import android.content.Context
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class JournalWorkState { ACTIVE, TERMINAL, MISSING, UNKNOWN }

enum class JournalAction { LEAVE, REQUEUE_UPLOAD, FAIL_INTERRUPTED }

data class JournalDecision(
    val action: JournalAction,
    val reason: String = "",
)

const val UPLOAD_JOURNAL_STALE_MS = 15L * 60 * 1000
const val EXTRACTION_JOURNAL_STALE_MS = 30L * 60 * 1000

fun journalWorkState(states: List<WorkInfo.State>): JournalWorkState = when {
    states.any {
        it == WorkInfo.State.RUNNING ||
            it == WorkInfo.State.ENQUEUED ||
            it == WorkInfo.State.BLOCKED
    } -> JournalWorkState.ACTIVE
    states.isNotEmpty() -> JournalWorkState.TERMINAL
    else -> JournalWorkState.MISSING
}

private fun QueuedUpload.lastActivityMs(): Long =
    maxOf(heartbeatAtMs, startedAtMs, workRequestedAtMs, createdAtMs)

/**
 * The recovery decision for one queue row (parity #41).
 *
 * A row the user has not started yet (`workRequestedAtMs == 0`)
 * is never touched — waiting for the destination pick is a valid
 * state, not a stuck upload. A started row with live WorkManager
 * work is left alone. A started row whose work vanished is
 * requeued when its file survived, or failed by name when it did
 * not. Extraction has no WorkManager record, so process start
 * (where no extraction can still be running in this process) or
 * a stale heartbeat settles it as interrupted, link retained for
 * the sheet retry.
 */
fun journalDecision(
    item: QueuedUpload,
    workState: JournalWorkState,
    localFileExists: Boolean,
    nowMs: Long,
    processStart: Boolean = false,
): JournalDecision {
    val age = nowMs - item.lastActivityMs()
    return when (item.status) {
        UploadStatus.EXTRACTING -> {
            if (processStart || age > EXTRACTION_JOURNAL_STALE_MS) {
                JournalDecision(
                    JournalAction.FAIL_INTERRUPTED,
                    "Extraction was interrupted before a file was downloaded — " +
                        "open the queue sheet and tap Upload to try again.",
                )
            } else {
                JournalDecision(JournalAction.LEAVE)
            }
        }
        UploadStatus.UPLOADING -> {
            if (workState == JournalWorkState.ACTIVE) {
                JournalDecision(JournalAction.LEAVE)
            } else if (!processStart && age <= UPLOAD_JOURNAL_STALE_MS &&
                workState == JournalWorkState.UNKNOWN
            ) {
                JournalDecision(JournalAction.LEAVE)
            } else if (localFileExists) {
                JournalDecision(
                    JournalAction.REQUEUE_UPLOAD,
                    "Upload was interrupted — recovered and queued again.",
                )
            } else {
                JournalDecision(
                    JournalAction.FAIL_INTERRUPTED,
                    "Upload was interrupted and the queued file is missing — tap Retry; with a shared link it re-downloads.",
                )
            }
        }
        UploadStatus.QUEUED -> {
            if (item.workRequestedAtMs <= 0L) {
                JournalDecision(JournalAction.LEAVE)
            } else if (workState == JournalWorkState.ACTIVE &&
                (item.startedAtMs >= item.workRequestedAtMs || age <= UPLOAD_JOURNAL_STALE_MS)
            ) {
                // live work that actually started, or fresh work
                // still within its start window — leave it
                JournalDecision(JournalAction.LEAVE)
            } else if (!processStart && age <= UPLOAD_JOURNAL_STALE_MS) {
                JournalDecision(JournalAction.LEAVE)
            } else if (localFileExists) {
                JournalDecision(
                    JournalAction.REQUEUE_UPLOAD,
                    "Queued upload had no running worker — recovered and queued again.",
                )
            } else {
                JournalDecision(
                    JournalAction.FAIL_INTERRUPTED,
                    "Queued upload was interrupted and its file is missing — tap Retry; with a shared link it re-downloads.",
                )
            }
        }
        UploadStatus.DONE, UploadStatus.FAILED -> JournalDecision(JournalAction.LEAVE)
    }
}

/**
 * Reconciles durable queue rows against WorkManager reality.
 * Runs on app start and when the queue opens; every recovery is
 * written to upload history and named on the row.
 */
class UploadJournalReconciler(
    private val context: Context,
    private val queue: UploadQueue,
    private val logStore: UploadLogStore,
    private val notifier: UploadNotifier,
) {
    suspend fun reconcile(processStart: Boolean = false): List<String> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val notes = mutableListOf<String>()
            for (item in queue.list()) {
                val workState = runCatching {
                    val infos = WorkManager.getInstance(context)
                        .getWorkInfosForUniqueWork(UploadWorker.uniqueName(item.id))
                        .get()
                    journalWorkState(infos.map { it.state })
                }.getOrElse { error ->
                    Log.w("ImgVault", "upload journal: work lookup failed for ${item.id}: ${error.message}")
                    JournalWorkState.UNKNOWN
                }
                val localFile = queue.localFile(item)
                val decision = journalDecision(
                    item = item,
                    workState = workState,
                    localFileExists = localFile?.let { it.exists() && it.length() > 0 } == true,
                    nowMs = now,
                    processStart = processStart,
                )
                when (decision.action) {
                    JournalAction.LEAVE -> Unit
                    JournalAction.FAIL_INTERRUPTED -> {
                        val failed = item.copy(
                            status = UploadStatus.FAILED,
                            progress = 0,
                            error = decision.reason,
                            heartbeatAtMs = now,
                        )
                        queue.update(failed)
                        logStore.appendQuietly(
                            uploadLogEntry(failed, UploadLogStatus.RECOVERED, decision.reason, nowMs = now),
                        )
                        notifier.notifyFailure(
                            queueId = failed.id,
                            itemTitle = failed.title.ifBlank { failed.fileName },
                            hosts = uploadLogHosts(failed),
                            reason = decision.reason,
                        )
                        notes += "${failed.fileName}: ${decision.reason}"
                    }
                    JournalAction.REQUEUE_UPLOAD -> {
                        val runId = UUID.randomUUID().toString()
                        val recovered = item.copy(
                            status = UploadStatus.QUEUED,
                            progress = 0,
                            error = "",
                            warning = decision.reason,
                            runId = runId,
                            workRequestedAtMs = now,
                            startedAtMs = 0L,
                            heartbeatAtMs = now,
                            attemptCount = item.attemptCount + 1,
                        )
                        queue.update(recovered)
                        val request = OneTimeWorkRequestBuilder<UploadWorker>()
                            .setInputData(
                                workDataOf(
                                    UploadWorker.KEY_QUEUE_ID to recovered.id,
                                    UploadWorker.KEY_RUN_ID to runId,
                                ),
                            )
                            .build()
                        WorkManager.getInstance(context).enqueueUniqueWork(
                            UploadWorker.uniqueName(recovered.id),
                            ExistingWorkPolicy.REPLACE,
                            request,
                        )
                        logStore.appendQuietly(
                            uploadLogEntry(recovered, UploadLogStatus.RECOVERED, decision.reason, nowMs = now),
                        )
                        notes += "${recovered.fileName}: ${decision.reason}"
                    }
                }
            }
            if (notes.isNotEmpty()) {
                Log.i("ImgVault", "upload journal recovered ${notes.size} row(s)")
            }
            notes
        }
}
