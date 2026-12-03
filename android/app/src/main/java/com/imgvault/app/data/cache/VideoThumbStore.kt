package com.imgvault.app.data.cache

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Log
import com.imgvault.app.core.terabox.TeraBoxClient
import com.imgvault.app.data.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Video thumbnails on disk — `filesDir/thumbs/<itemId>.jpg`.
 *
 * The bug (1.0.47): a video tile with no stored thumbnail URL decoded a
 * frame over the network with Coil's VideoFrameDecoder, from a TeraBox
 * dlink that expires in 8h and is usually stale by the time the tile
 * scrolls into view — slow per tile, blank on failure, and re-done on
 * every gallery entry because nothing was ever kept. Now the first
 * display of a tile fetches the frame ONCE (stored thumbnail URL first,
 * then a fresh TeraBox thumbnail, then a fresh dlink + frame grab) and
 * stores it; every later open loads the file — instant, no blank tiles.
 *
 * The bytes are validated as an image before they are stored, so a
 * corrupt download can never blank a tile forever. Writes go through a
 * temp file + rename, so a killed write never leaves a half file behind.
 */
class VideoThumbStore(
    private val dir: File,
    private val http: OkHttpClient,
    private val teraBoxClient: TeraBoxClient? = null,
) {
    /** the file on disk for this item, when it holds a valid thumbnail */
    fun get(itemId: String): File? {
        val file = fileFor(itemId)
        return if (file.isFile && file.length() > 0) file else null
    }

    fun has(itemId: String): Boolean = get(itemId) != null

    /**
     * Fetch the thumbnail for a video item once and store it. Returns the
     * file, or null when nothing worked — the caller keeps the old
     * network path as the fallback. Runs on IO; safe to call from a tile.
     */
    suspend fun fetchAndStore(item: MediaItem, provider: String): File? =
        withContext(Dispatchers.IO) {
            get(item.id)?.let { return@withContext it }

            // 1. the stored thumbnail URL — a plain download, no TeraBox
            //    API call at all when the row still carries a live one.
            val storedThumb = item.thumbnail(provider).ifEmpty { item.videoThumbnailUrl }
            downloadBytes(storedThumb)?.let { bytes ->
                storeBytes(item.id, bytes)?.let { return@withContext it }
            }

            // 2. a fresh thumbnail from TeraBox, then 3. a fresh dlink
            //    whose first frame is grabbed and stored.
            val fsId = item.teraboxFsId
            if (fsId.isNotEmpty() && teraBoxClient != null) {
                runCatching { teraBoxClient.resolveThumbnail(fsId) }.getOrNull()?.let { url ->
                    downloadBytes(url)?.let { bytes ->
                        storeBytes(item.id, bytes)?.let { return@withContext it }
                    }
                }
                runCatching { teraBoxClient.resolveDlink(fsId, item.title) }.getOrNull()?.let { dlink ->
                    frameFromUrl(item.id, dlink)?.let { return@withContext it }
                }
            }

            // 4. last resort: a frame from the stored video URL itself.
            val videoUrl = item.displayVideo(provider)?.url.orEmpty()
            if (videoUrl.isNotEmpty()) frameFromUrl(item.id, videoUrl) else null
        }

    /** store already-downloaded bytes — the unit-testable half of the store */
    fun storeBytes(itemId: String, bytes: ByteArray): File? {
        if (!isImageBytes(bytes)) {
            Log.w("ImgVault", "video thumb: refusing ${bytes.size} non-image bytes for $itemId")
            return null
        }
        return runCatching {
            dir.mkdirs()
            val target = fileFor(itemId)
            val tmp = File(dir, "${target.name}.${System.nanoTime()}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return@runCatching null
            }
            target
        }.onFailure {
            Log.w("ImgVault", "video thumb: store failed for $itemId: ${it.message}")
        }.getOrNull()
    }

    private fun fileFor(itemId: String): File {
        val safe = itemId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dir, "$safe.jpg")
    }

    private fun downloadBytes(url: String): ByteArray? {
        if (url.isBlank()) return null
        return runCatching {
            val request = Request.Builder().url(url).get().build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching null
                val bytes = response.body?.bytes() ?: return@runCatching null
                if (bytes.size > MAX_THUMB_BYTES) {
                    Log.w("ImgVault", "video thumb: refusing ${bytes.size} bytes from $url")
                    return@runCatching null
                }
                bytes
            }
        }.onFailure {
            Log.w("ImgVault", "video thumb: download failed from $url: ${it.message}")
        }.getOrNull()
    }

    /** grab the first frame of a video URL and store it as a JPEG */
    private fun frameFromUrl(itemId: String, url: String): File? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(url, emptyMap())
            val frame = retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val scaled = scaleDown(frame, MAX_THUMB_EDGE_PX)
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                if (scaled !== frame) frame.recycle()
                storeBytes(itemId, out.toByteArray())
            }
        } catch (error: Exception) {
            Log.w("ImgVault", "video thumb: frame grab failed for $itemId: ${error.message}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleDown(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }

    companion object {
        /** a thumbnail is small; anything bigger is not a thumbnail */
        const val MAX_THUMB_BYTES = 2 * 1024 * 1024
        const val MAX_THUMB_EDGE_PX = 480

        /** magic bytes only — BitmapFactory is an Android stub in JVM tests */
        fun isImageBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 64) return false
            return isJpeg(bytes) || isPng(bytes) || isGif(bytes) || isWebP(bytes)
        }

        private fun isJpeg(b: ByteArray) = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        private fun isPng(b: ByteArray) =
            b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()

        private fun isGif(b: ByteArray) =
            b[0] == 0x47.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte()

        private fun isWebP(b: ByteArray) =
            b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x46.toByte()
    }
}
