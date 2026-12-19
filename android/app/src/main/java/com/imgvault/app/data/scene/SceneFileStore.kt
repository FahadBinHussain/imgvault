package com.imgvault.app.data.scene

import android.content.Context
import android.util.Log
import com.imgvault.app.core.ServiceLocator
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.terabox.TeraBoxMintOutcome
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.model.MediaItem
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Request

/**
 * The scene viewer's byte supply (parity #2): downloads the .spz
 * NATIVELY (OkHttp — no CORS, fresh host links, real progress) into
 * `cacheDir/scene_cache`, then the bundled viewer page reads it back
 * same-origin through the WebView interceptor. The extension caches
 * the same bytes in IndexedDB; here the native cache is the one
 * store, so Settings → Clear cache (AppCache) really clears it and
 * the page's own IndexedDB cache is disabled in the Android entry.
 *
 * Size-aware: the cache is capped and oldest scenes evict first
 * ([sceneCacheEvictions]); the scene just opened is never evicted.
 * Every failure throws [ImgVaultException] with the exact reason —
 * host, HTTP status, mint errno text, Telegram's own description —
 * never a blank pane pretending.
 */
object SceneFileStore {

    private const val TAG = "ImgVault"
    private const val CAP_BYTES = 512L * 1024 * 1024

    /** where cached scenes live — AppCache clears this with the rest */
    fun cacheDir(context: Context): File = File(context.cacheDir, "scene_cache")

    /**
     * The scene file on disk, downloading it first when the cache
     * misses. [onProgress] names each step; byte counts ride along
     * during the download (total -1 when the host sends no length).
     */
    suspend fun ensureSceneFile(
        context: Context,
        item: MediaItem,
        onProgress: (step: String, bytesRead: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = cacheDir(context).apply { mkdirs() }
        val target = File(dir, sceneCacheFileName(item))
        if (target.isFile && target.length() >= 1024) {
            val head = target.inputStream().use { it.readNBytesCompat(200) }
            val failure = sceneBytesFailure(target.length(), head, item.spzFileSize)
            if (failure == null) {
                target.setLastModified(System.currentTimeMillis())
                onProgress("Loaded from cache", target.length(), target.length())
                return@withContext target
            }
            Log.w(TAG, "scene cache for ${item.id} invalid ($failure) — re-downloading")
            target.delete()
        }

        val plan = sceneFetchPlan(item)
        val (url, hostLabel) = when (plan) {
            is SceneFetchPlan.Missing -> throw ImgVaultException(plan.reason)
            is SceneFetchPlan.DirectUrl -> plan.url to plan.hostLabel
            is SceneFetchPlan.TeraBoxFresh -> {
                onProgress("Minting a fresh TeraBox link…", 0, -1)
                mintTeraBoxDlink(context, item, plan, onProgress) to "TeraBox"
            }
            is SceneFetchPlan.TelegramFile -> {
                onProgress("Asking Telegram for the scene file…", 0, -1)
                telegramFileUrl(item, plan.fileId) to "Telegram"
            }
        }

        onProgress("Downloading scene file from $hostLabel…", 0, item.spzFileSize ?: -1)
        downloadTo(url, hostLabel, target, item, onProgress)
        evictOverCap(dir, keepName = target.name)
        target
    }

    /** fresh dlink, with the tile heal's session-refresh retry (1.0.63) */
    private suspend fun mintTeraBoxDlink(
        context: Context,
        item: MediaItem,
        plan: SceneFetchPlan.TeraBoxFresh,
        onProgress: (String, Long, Long) -> Unit,
    ): String {
        suspend fun mintOnce(): TeraBoxMintOutcome =
            ServiceLocator.teraBoxClient.resolveDlinkDetailed(
                fsId = plan.fsId,
                fileName = item.fileName.ifEmpty { item.title },
                knownPath = plan.path,
            )
        var outcome = mintOnce()
        val failed = outcome as? TeraBoxMintOutcome.Failed
        if (failed != null && (failed.needsVerify || failed.needsLogin)) {
            Log.i(
                TAG,
                "scene viewer: ${failed.message} — refreshing page " +
                    "context and retrying the mint once",
            )
            onProgress("Refreshing TeraBox session…", 0, -1)
            val refreshed = com.imgvault.app.core.coroutines.runCatchingCancellable {
                ServiceLocator.teraBoxSessionRefresher.refresh(context)
            }.getOrDefault(false)
            if (refreshed) outcome = mintOnce()
        }
        return when (outcome) {
            is TeraBoxMintOutcome.Success -> outcome.url
            is TeraBoxMintOutcome.Failed -> throw ImgVaultException(
                "The scene file could not be fetched from TeraBox: ${outcome.message}",
            )
        }
    }

    /**
     * Bot API getFile → file URL. The token rides in the request URL
     * (that is the Bot API's shape) but never in a message, log or
     * the viewer page — the page only ever sees /scene.spz.
     */
    private fun telegramFileUrl(item: MediaItem, fileId: String): String {
        val size = item.spzFileSize
        if (size != null && size > 20L * 1024 * 1024) {
            throw ImgVaultException(
                "This scene is ${size / (1024 * 1024)} MB on Telegram — the Bot API " +
                    "reads files back only up to 20 MB, so it cannot be opened " +
                    "in the app. Open it from the extension.",
            )
        }
        val token = ServiceLocator.settings.telegramBotToken
            ?: throw ImgVaultException(
                "This scene lives on Telegram, but no bot token is configured. " +
                    "Add it in Settings.",
            )
        val request = Request.Builder()
            .url("https://api.telegram.org/bot$token/getFile?file_id=$fileId")
            .get()
            .build()
        val body = ServiceLocator.http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful && text.isEmpty()) {
                throw ImgVaultException(
                    "Telegram getFile failed (HTTP ${response.code}) — tap Retry.",
                )
            }
            text
        }
        val root = runCatching { Json.parseToJsonElement(body).asJsonObjectOrEmpty() }
            .getOrElse {
                throw ImgVaultException("Telegram getFile answered with something that is not JSON")
            }
        if (root["ok"].asTextOrEmpty() != "true") {
            val description = root["description"].asTextOrEmpty()
                .ifEmpty { "unknown error" }
            throw ImgVaultException("Telegram refused to hand over the scene file: $description")
        }
        val filePath = root["result"].asJsonObjectOrEmpty()["file_path"].asTextOrEmpty()
        if (filePath.isEmpty()) {
            throw ImgVaultException("Telegram did not return a file path for the scene file")
        }
        return "https://api.telegram.org/file/bot$token/$filePath"
    }

    /** stream to a .part file, validate, then rename into place */
    private fun downloadTo(
        url: String,
        hostLabel: String,
        target: File,
        item: MediaItem,
        onProgress: (String, Long, Long) -> Unit,
    ) {
        if (!isFetchableHttpUrl(url)) {
            throw ImgVaultException(
                "The scene file link from $hostLabel is not a fetchable URL — " +
                    "it was stored as a relative path with no host handle to " +
                    "resolve it from. Open it from the extension.",
            )
        }
        val request = try {
            Request.Builder().url(url).get().build()
        } catch (error: IllegalArgumentException) {
            throw ImgVaultException(
                "The scene file link from $hostLabel could not be used — " +
                    "it is not a valid web address. Open it from the extension.",
            )
        }
        val part = File(target.parentFile, target.name + ".part")
        try {
            ServiceLocator.http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ImgVaultException(
                        "$hostLabel answered HTTP ${response.code} for the scene " +
                            "file — the stored link may be expired or the file " +
                            "removed. Tap Retry.",
                    )
                }
                val body = response.body ?: throw ImgVaultException(
                    "$hostLabel returned no body for the scene file — tap Retry.",
                )
                val total = body.contentLength().takeIf { it > 0 }
                    ?: item.spzFileSize ?: -1L
                var read = 0L
                body.byteStream().use { input ->
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            read += count
                            onProgress(
                                "Downloading scene file from $hostLabel…",
                                read,
                                total,
                            )
                        }
                    }
                }
                val head = part.inputStream().use { it.readNBytesCompat(200) }
                sceneBytesFailure(read, head, item.spzFileSize)?.let { failure ->
                    throw ImgVaultException(
                        "The scene file from $hostLabel is unusable: $failure.",
                    )
                }
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
        } catch (error: Exception) {
            part.delete()
            throw error
        }
    }

    private fun evictOverCap(dir: File, keepName: String) {
        val entries = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".spz") }
            ?.map { SceneCacheEntry(it.name, it.length(), it.lastModified()) }
            ?: return
        for (name in sceneCacheEvictions(entries, CAP_BYTES, keepName)) {
            Log.i(TAG, "scene cache over cap — evicting $name")
            File(dir, name).delete()
        }
    }

    /** InputStream.readNBytes is API 33+; minSdk is 26 */
    private fun java.io.InputStream.readNBytesCompat(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = read(buffer, read, count - read)
            if (n < 0) break
            read += n
        }
        return buffer.copyOf(read)
    }
}
