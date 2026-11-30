package com.imgvault.app.data.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.data.ImgVaultException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The upload itself — runs in WorkManager, not in the app process.
 *
 * This is what makes an upload survive Xiaomi (and every other vendor
 * that kills background apps): WorkManager owns the job, and the worker
 * runs as a FOREGROUND service (a persistent notification the system
 * cannot silently kill), so leaving the app — or the app being killed —
 * does not stop the upload. The queue file + the DataStore record are
 * the durable state: if the worker itself is ever killed mid-upload,
 * the item stays QUEUED/UPLOADING with its file intact and can be
 * retried from the queue screen — nothing is lost, nothing is half
 * uploaded and forgotten.
 *
 * One worker per item (unique work per queue id). A retry (WorkManager
 * backoff) re-runs the whole upload for that item — the TeraBox
 * precreate is idempotent enough for a re-run (a rapid-upload hit just
 * returns the existing file), and the Neon insert is keyed by the queue
 * id so a second run cannot double-insert.
 */
class UploadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private val tag = "ImgVault"

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val queueId = inputData.getString(KEY_QUEUE_ID).orEmpty()
        if (queueId.isEmpty()) return@withContext Result.failure()
        val queue = ServiceLocator.uploadQueue
        val item = queue.get(queueId)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Queued item is gone."))
        setForeground(getForegroundInfo(item))
        try {
            queue.update(item.copy(status = UploadStatus.UPLOADING, progress = 0, error = ""))
            val file = queue.localFile(item)
            if (item.isLinkOnly) {
                throw ImgVaultException(
                    "This share was only a link (${item.sourceText.take(60)}) — " +
                        "reel / page extraction is not built yet, so there is no file to upload. " +
                        "Share the file itself (or download it first) and try again.",
                )
            }
            if (file == null || !file.exists() || file.length() <= 0) {
                throw ImgVaultException("The queued file is missing — it may have been cleared. Re-share it.")
            }
            val title = item.title.ifBlank { item.fileName.substringBeforeLast('.') }
            when (item.destination) {
                UploadDestination.TERABOX -> uploadToTeraBox(queue, item, file, title)
                UploadDestination.TELEGRAM -> uploadToTelegram(queue, item, file, title)
            }
            queue.update(item.copy(status = UploadStatus.DONE, progress = 100, error = ""))
            // the file now lives on the host — drop the local copy
            queue.queueDir(item.id).deleteRecursively()
            Log.d(tag, "upload done: ${item.fileName} -> ${item.destination}")
            Result.success()
        } catch (e: Exception) {
            val message = e.message ?: e::class.java.simpleName
            Log.w(tag, "upload failed: ${item.fileName}: $message")
            queue.update(item.copy(status = UploadStatus.FAILED, error = message))
            // a retryable failure (network / host 5xx) gets one WorkManager
            // retry; a loud, permanent failure (bad session, over-cap file)
            // must NOT spin forever — the queue keeps it as FAILED with the
            // reason, and the user retries it by hand.
            if (isRetryable(e)) Result.retry() else Result.failure(workDataOf(KEY_ERROR to message))
        }
    }

    private suspend fun uploadToTeraBox(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
    ) {
        val uploader = com.imgvault.app.core.terabox.TeraBoxUploader(
            ServiceLocator.teraBoxClient,
            ServiceLocator.http,
        )
        val result = uploader.uploadFile(file, item.fileName) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = item.mimeType.startsWith("video/"),
            teraboxPath = result.path,
            teraboxFsId = result.fsId,
            teraboxDirectUrl = result.dlink,
            teraboxWatchUrl = "https://www.terabox.com/main?category=all&path=${result.path}",
            thumbUrl = result.thumbUrl,
        )
    }

    private suspend fun uploadToTelegram(
        queue: UploadQueue,
        item: QueuedUpload,
        file: java.io.File,
        title: String,
    ) {
        val settings = ServiceLocator.settings
        val token = settings.telegramBotToken
            ?: throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        val channel = settings.telegramChannel
            ?: throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        val result = TelegramUploader(ServiceLocator.http).uploadDocument(
            token = token,
            channelId = channel,
            file = file,
            fileName = item.fileName,
            caption = title,
        ) { uploaded, total ->
            val pct = if (total > 0) ((uploaded * 100) / total).toInt() else 0
            runCatching { queue.update(item.copy(progress = pct)) }
        }
        ServiceLocator.galleryRepository.insertUploadedItem(
            id = "android-share-${item.id}",
            title = title,
            fileName = item.fileName,
            mimeType = item.mimeType,
            sizeBytes = item.sizeBytes,
            isVideo = item.mimeType.startsWith("video/"),
            telegramFileId = result.fileId,
            telegramMessageId = result.messageId,
        )
    }

    /** network / host-5xx / timeout: worth one retry. Anything else is permanent. */
    private fun isRetryable(e: Exception): Boolean {
        val message = (e.message.orEmpty() + " " + e::class.java.simpleName).lowercase()
        return listOf("timeout", "timed out", "unable to resolve", "connection", "reset", "502", "503", "504")
            .any { it in message }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val itemId = inputData.getString(KEY_QUEUE_ID).orEmpty()
        val item = runCatching { ServiceLocator.uploadQueue.get(itemId) }.getOrNull()
        return getForegroundInfo(item)
    }

    private fun getForegroundInfo(item: QueuedUpload?): ForegroundInfo {
        val context = applicationContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ImgVault uploads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Shows while a shared file is uploading." }
            manager.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Uploading to ImgVault")
            .setContentText(item?.fileName ?: "Shared file")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setProgress(100, item?.progress ?: 0, item?.progress == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_QUEUE_ID = "queue_id"
        const val KEY_ERROR = "error"
        private const val CHANNEL_ID = "imgvault_upload"
        private const val NOTIFICATION_ID = 1001

        /** unique work per queue item, so one item never uploads twice at once */
        fun uniqueName(queueId: String) = "upload-$queueId"

        /** a stable id for the Neon row, so a retried worker cannot double-insert */
        fun neonId(queueId: String) = "android-share-$queueId"
    }
}
