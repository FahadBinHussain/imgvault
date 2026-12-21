package com.imgvault.app.data.upload

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.imgvault.app.MainActivity

data class UploadNotificationText(val title: String, val body: String)

fun uploadSuccessNotificationText(
    itemTitle: String,
    hosts: List<String>,
    warning: String = "",
): UploadNotificationText {
    val where = hosts.filter { it.isNotBlank() }.joinToString(", ")
    val title = if (warning.isBlank()) "Upload complete" else "Upload saved with a warning"
    val body = buildString {
        append(itemTitle.ifBlank { "Shared file" })
        if (where.isNotEmpty()) append(" → ").append(where)
        if (warning.isNotBlank()) append(". ").append(sanitizeUploadLogMessage(warning))
    }
    return UploadNotificationText(title, body)
}

fun uploadFailureNotificationText(
    itemTitle: String,
    hosts: List<String>,
    reason: String,
): UploadNotificationText {
    val where = hosts.filter { it.isNotBlank() }.joinToString(", ")
    val body = buildString {
        append(itemTitle.ifBlank { "Shared file" })
        if (where.isNotEmpty()) append(" → ").append(where)
        append(": ").append(sanitizeUploadLogMessage(reason).ifBlank { "upload failed" })
    }
    return UploadNotificationText("Upload failed", body)
}

/**
 * Completion/failure notifications (parity #42).
 *
 * The foreground-service progress notification already exists in
 * [UploadWorker]; this is the terminal result the user can tap
 * after leaving the app. Permission is requested in context from
 * the queue sheet; denied permission simply means no result
 * notification — uploads never depend on it.
 */
class UploadNotifier(private val context: Context) {
    fun notifySuccess(
        queueId: String,
        itemId: String?,
        itemTitle: String,
        hosts: List<String>,
        warning: String = "",
    ): Boolean {
        val text = uploadSuccessNotificationText(itemTitle, hosts, warning)
        return notify(
            queueId = queueId,
            text = text,
            openRoute = if (itemId.isNullOrBlank()) ROUTE_QUEUE else ROUTE_DETAIL,
            itemId = itemId,
            success = warning.isBlank(),
        )
    }

    fun notifyFailure(
        queueId: String,
        itemTitle: String,
        hosts: List<String>,
        reason: String,
    ): Boolean = notify(
        queueId = queueId,
        text = uploadFailureNotificationText(itemTitle, hosts, reason),
        openRoute = ROUTE_QUEUE,
        itemId = null,
        success = false,
    )

    private fun notify(
        queueId: String,
        text: UploadNotificationText,
        openRoute: String,
        itemId: String?,
        success: Boolean,
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel()
        val intent = Intent(context, MainActivity::class.java).apply {
            // NEW_TASK is required from a notification; with the
            // singleTask MainActivity it lands in the existing task
            // (CLEAR_TOP|SINGLE_TOP), never a second recents entry
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_ROUTE, openRoute)
            putExtra(EXTRA_QUEUE_ID, queueId)
            if (!itemId.isNullOrBlank()) putExtra(EXTRA_ITEM_ID, itemId)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            queueId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(
                if (success) {
                    android.R.drawable.stat_sys_upload_done
                } else {
                    android.R.drawable.stat_notify_error
                },
            )
            .setContentTitle(text.title)
            .setContentText(text.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.body))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context)
                .notify(notificationId(queueId), notification)
            true
        }.getOrDefault(false)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "ImgVault upload results",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Tells you when an upload finishes or fails."
            },
        )
    }

    companion object {
        const val CHANNEL_ID = "imgvault_upload_results"
        const val EXTRA_OPEN_ROUTE = "imgvault.open_route"
        const val EXTRA_QUEUE_ID = "imgvault.queue_id"
        const val EXTRA_ITEM_ID = "imgvault.item_id"
        const val ROUTE_QUEUE = "queue"
        const val ROUTE_DETAIL = "detail"

        fun notificationId(queueId: String): Int =
            2000 + (queueId.hashCode() and 0x3fffffff)
    }
}
