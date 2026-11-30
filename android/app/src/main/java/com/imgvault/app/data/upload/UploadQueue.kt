package com.imgvault.app.data.upload

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.uploadQueueDataStore by preferencesDataStore(name = "upload_queue")

/** where a queued file goes: TeraBox (the main store) or Telegram (Bot API). */
@Serializable
enum class UploadDestination { TERABOX, TELEGRAM }

/** a queued share: QUEUED until the user picks a destination and starts it. */
@Serializable
enum class UploadStatus { QUEUED, UPLOADING, DONE, FAILED }

/**
 * One item the user shared into the app.
 *
 * The file itself lives in the app's private storage
 * (`filesDir/upload-queue/<id>/<fileName>`), so the queue survives the
 * source app being killed, the share URI permission expiring, and the
 * ImgVault app itself being killed — the queue is the source of truth,
 * not a memory list. `sourceText` holds a shared URL / text when the
 * share carried no file at all.
 */
@Serializable
data class QueuedUpload(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sourceApp: String,
    val sourceText: String = "",
    val localFileName: String = "",
    val status: UploadStatus = UploadStatus.QUEUED,
    val destination: UploadDestination = UploadDestination.TERABOX,
    val title: String = "",
    val progress: Int = 0,
    val error: String = "",
    val createdAtMs: Long = 0L,
) {
    /** a share that carried only a URL / text, no file */
    val isLinkOnly: Boolean get() = localFileName.isEmpty() && sourceText.isNotBlank()
}

/**
 * The share queue: persistent, and the only place a shared file lives.
 *
 * The queue is a JSON array in DataStore (no Room — the list is small and
 * the app already uses DataStore), and each file is copied into internal
 * storage at intake, so a queued item is fully self-contained. WorkManager
 * reads the same queue, so an upload keeps going (and can be retried) even
 * after Xiaomi kills the app.
 */
class UploadQueue(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }
    private val key = stringPreferencesKey("queued_uploads")
    private val tag = "ImgVault"

    val items: Flow<List<QueuedUpload>> =
        context.uploadQueueDataStore.data.map { prefs ->
            val raw = prefs[key].orEmpty()
            if (raw.isBlank()) emptyList()
            else runCatching { json.decodeFromString<List<QueuedUpload>>(raw) }.getOrDefault(emptyList())
        }

    suspend fun list(): List<QueuedUpload> = items.first()

    suspend fun get(id: String): QueuedUpload? = list().firstOrNull { it.id == id }

    private suspend fun saveAll(items: List<QueuedUpload>) {
        context.uploadQueueDataStore.edit { prefs ->
            prefs[key] = json.encodeToString(items)
        }
    }

    suspend fun add(item: QueuedUpload) {
        val all = list().toMutableList()
        all.removeAll { it.id == item.id }
        all.add(0, item)
        saveAll(all)
    }

    suspend fun update(item: QueuedUpload) {
        val all = list().toMutableList()
        val i = all.indexOfFirst { it.id == item.id }
        if (i >= 0) all[i] = item else all.add(0, item)
        saveAll(all)
    }

    suspend fun remove(id: String) {
        saveAll(list().filter { it.id != id })
        queueDir(id).deleteRecursively()
    }

    /** the private dir holding one queued item's file */
    fun queueDir(id: String): File = File(context.filesDir, "upload-queue/$id")

    /** the local file for a queued item (null when it is a link-only share) */
    fun localFile(item: QueuedUpload): File? =
        if (item.localFileName.isEmpty()) null
        else File(queueDir(item.id), item.localFileName)

    /**
     * Take a share intent and put every shared file / text into the queue.
     *
     * Files are COPIED into internal storage at intake — the content URI
     * permission dies with the share, and the source app may be killed, so
     * holding the URI alone would leave a queue of dead links. Returns the
     * number of items queued. A share that carries nothing readable fails
     * loudly (returns 0 and logs why) instead of queueing a ghost.
     */
    suspend fun enqueueShare(intent: Intent): Int = withContext(Dispatchers.IO) {
        val sourceApp = intent.getStringExtra("android.intent.extra.SENDING_PACKAGE")
            ?: intent.`package`
            ?: "another app"
        var queued = 0
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                if (stream != null) {
                    if (enqueueStream(stream, sourceApp)) queued++
                } else if (text.isNotBlank()) {
                    add(
                        QueuedUpload(
                            id = UUID.randomUUID().toString(),
                            fileName = text.take(80),
                            mimeType = "text/plain",
                            sizeBytes = text.length.toLong(),
                            sourceApp = sourceApp,
                            sourceText = text,
                            createdAtMs = System.currentTimeMillis(),
                        ),
                    )
                    queued++
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val streams = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                for (stream in streams) {
                    if (enqueueStream(stream, sourceApp)) queued++
                }
                if (streams.isEmpty()) {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                    if (text.isNotBlank()) {
                        add(
                            QueuedUpload(
                                id = UUID.randomUUID().toString(),
                                fileName = text.take(80),
                                mimeType = "text/plain",
                                sizeBytes = text.length.toLong(),
                                sourceApp = sourceApp,
                                sourceText = text,
                                createdAtMs = System.currentTimeMillis(),
                            ),
                        )
                        queued++
                    }
                }
            }
        }
        Log.d(tag, "upload queue: enqueued $queued item(s) from $sourceApp")
        queued
    }

    /** copy one shared stream into internal storage and queue it */
    private suspend fun enqueueStream(uri: Uri, sourceApp: String): Boolean {
        val id = UUID.randomUUID().toString()
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }
        var name = ""
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx >= 0) name = cursor.getString(nameIdx).orEmpty()
                if (sizeIdx >= 0) {
                    // size is read again from the copied file below
                }
            }
        }
        if (name.isBlank()) {
            name = uri.lastPathSegment?.substringAfterLast('/').orEmpty()
                .ifBlank { "shared-${System.currentTimeMillis()}" }
        }
        // keep the name a plain file name (no path separators from the sender)
        name = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "shared-file" }
        val dir = queueDir(id).apply { mkdirs() }
        val outFile = File(dir, name)
        val bytes = try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(outFile).use { output -> input.copyTo(output) }
            } ?: return false
            outFile.length()
        } catch (e: Exception) {
            Log.w(tag, "upload queue: could not copy shared file $uri: ${e.message}")
            dir.deleteRecursively()
            return false
        }
        if (bytes <= 0) {
            dir.deleteRecursively()
            return false
        }
        add(
            QueuedUpload(
                id = id,
                fileName = name,
                mimeType = mime,
                sizeBytes = bytes,
                sourceApp = sourceApp,
                localFileName = name,
                title = name.substringBeforeLast('.'),
                createdAtMs = System.currentTimeMillis(),
            ),
        )
        return true
    }
}
