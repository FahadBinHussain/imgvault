package com.imgvault.app.data.download

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.model.hostLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Download-to-device: the original file, not a resized/thumb variant,
 * into the device's Downloads/ImgVault folder.
 *
 * The app's existing storage model is plain file writes through a temp
 * file + rename (VideoThumbStore, UploadQueue) — MediaStore is that same
 * shape for a user-visible download: the row is created IS_PENDING (the
 * temp file), the bytes stream in, and the pending flag clears only when
 * the whole file landed (the rename). No storage permission is needed
 * for the app's own MediaStore rows on Android 10+. DownloadManager
 * was NOT used: it saves first and validates never, so an HTML watch
 * page would land as a file before anything could refuse it.
 *
 * Validation is the extension's (`downloads.js`): an HTML content-type
 * throws before a byte is written, an empty response throws after the
 * stream and the pending row is deleted — nothing half-saved ever
 * shows up in Downloads.
 */
class ItemDownloader(
    private val context: Context,
    private val http: OkHttpClient,
) {
    /**
     * Download [url] — the currently-playing/shown source — to the
     * device. Returns the saved display name. [onProgress] gets
     * (bytesRead, totalBytes); totalBytes is -1 when the server sends
     * no Content-Length.
     */
    suspend fun download(
        item: MediaItem,
        url: String,
        sourceKey: String,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): String = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException(
                "Download to device needs Android 10 or newer — this phone is API ${Build.VERSION.SDK_INT}.",
            )
        }
        val target = url.trim()
        if (target.isEmpty()) {
            throw DownloadValidationException(
                "\"${item.title.ifEmpty { "untitled" }}\": no ${hostLabel(sourceKey)} URL stored — nothing to download.",
            )
        }
        val request = Request.Builder().url(target).get().build()
        val response = try {
            http.newCall(request).execute()
        } catch (error: Exception) {
            throw IOException(
                "Download from ${hostLabel(sourceKey)} failed: ${error.message ?: error::class.java.simpleName}",
                error,
            )
        }
        response.use { res ->
            if (!res.isSuccessful) {
                throw IOException("${hostLabel(sourceKey)} responded ${res.code}")
            }
            val contentType = res.header("Content-Type").orEmpty()
            requireDownloadableContentType(contentType, sourceKey)
            val fileName = downloadFileName(item, target, contentType)
            val mimeType = contentType.split(";")[0].trim().lowercase()
                .ifEmpty { mimeTypeFor(fileName) }
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ImgVault")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Downloads could not take the file — the MediaStore insert returned nothing.")
            try {
                val body = res.body ?: throw IOException("${hostLabel(sourceKey)} returned no body")
                val totalBytes = body.contentLength()
                var bytesRead = 0L
                resolver.openOutputStream(uri)?.use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            bytesRead += read
                            onProgress(bytesRead, totalBytes)
                        }
                    }
                } ?: throw IOException("Downloads could not open the file for writing.")
                requireDownloadedBytes(bytesRead, sourceKey)
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                fileName
            } catch (error: Exception) {
                // nothing half-saved ever shows up in Downloads
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
        }
    }


    data class CachedDownload(
        val file: java.io.File,
        val fileName: String,
        val mimeType: String,
        val sourceKey: String,
    )

    /**
     * Download the original into cache for the system share sheet
     * (parity #44). Same validation as download-to-device: an HTML
     * watch page or empty body is refused and the partial cache
     * file is deleted, never handed to another app.
     */
    suspend fun downloadToCache(
        item: MediaItem,
        url: String,
        sourceKey: String,
    ): CachedDownload = withContext(Dispatchers.IO) {
        val target = url.trim()
        if (target.isEmpty()) {
            throw DownloadValidationException(
                "No ${hostLabel(sourceKey)} URL stored — there is no file to share.",
            )
        }
        val request = Request.Builder().url(target).get().build()
        val response = try {
            http.newCall(request).execute()
        } catch (error: Exception) {
            throw IOException(
                "Share download from ${hostLabel(sourceKey)} failed: " +
                    (error.message ?: error::class.java.simpleName),
                error,
            )
        }
        response.use { res ->
            if (!res.isSuccessful) {
                throw IOException("${hostLabel(sourceKey)} responded ${res.code}")
            }
            val contentType = res.header("Content-Type").orEmpty()
            requireDownloadableContentType(contentType, sourceKey)
            val fileName = downloadFileName(item, target, contentType)
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "imgvault-file" }
            val mimeType = contentType.split(";")[0].trim().lowercase()
                .ifEmpty { mimeTypeFor(fileName) }
            val dir = java.io.File(context.cacheDir, "share-out").apply { mkdirs() }
            val file = java.io.File(dir, fileName)
            try {
                val body = res.body ?: throw IOException("${hostLabel(sourceKey)} returned no body")
                var bytesRead = 0L
                file.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            bytesRead += read
                        }
                    }
                }
                requireDownloadedBytes(bytesRead, sourceKey)
                CachedDownload(file, fileName, mimeType, sourceKey)
            } catch (error: Exception) {
                file.delete()
                throw error
            }
        }
    }

    /**
     * Save already-decrypted bytes to Downloads/ImgVault (parity
     * #28): the vault download streams plaintext through [write]
     * straight into the MediaStore pending row — decrypted bytes
     * never touch shared storage as a temp file, and a failure
     * deletes the pending row so nothing half-saved shows up.
     * Returns the saved display name.
     */
    suspend fun saveStream(
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
        write: suspend (java.io.OutputStream) -> Long,
    ): String = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException(
                "Download to device needs Android 10 or newer — this phone is API ${Build.VERSION.SDK_INT}.",
            )
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { mimeTypeFor(fileName) })
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ImgVault")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Downloads could not take the file — the MediaStore insert returned nothing.")
        try {
            var written = 0L
            resolver.openOutputStream(uri)?.use { out ->
                written = write(ProgressOutputStream(out) { done -> onProgress(done, totalBytes) })
            } ?: throw IOException("Downloads could not open the file for writing.")
            if (written <= 0L) {
                throw IOException("Nothing was decrypted — the download would be an empty file.")
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            fileName
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    private class ProgressOutputStream(
        private val delegate: java.io.OutputStream,
        private val onBytes: (Long) -> Unit,
    ) : java.io.OutputStream() {
        private var total = 0L
        override fun write(b: Int) { delegate.write(b); total += 1; onBytes(total) }
        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len); total += len; onBytes(total)
        }
        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    private fun mimeTypeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
    }
}
