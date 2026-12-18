package com.imgvault.app.data.cache

import android.content.Context
import coil.Coil
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app's disposable caches (parity #43) — what "Clear cache" in
 * Settings actually clears, measured before and after so the result
 * names real freed bytes, never a guess:
 * - Coil's image disk cache (`cacheDir/image_cache`) + memory cache
 * - the video-thumbnail store (`filesDir/thumbs`)
 * - downloaded 3D scene files (`cacheDir/scene_cache`, parity #2)
 *
 * NOT cleared: the upload queue (user files awaiting upload), the
 * gallery Room cache (the feed itself), settings, or secrets. Those
 * are data, not cache.
 */
object AppCache {

    /** bytes the disposable caches hold right now */
    suspend fun sizeBytes(context: Context): Long = withContext(Dispatchers.IO) {
        cacheDirs(context).sumOf { dirSize(it) }
    }

    /**
     * Clear the disposable caches. Returns the bytes actually freed
     * (measured before minus measured after — a file that refuses to
     * delete simply stays counted, so the number never overstates).
     */
    suspend fun clear(context: Context): Long = withContext(Dispatchers.IO) {
        val before = cacheDirs(context).sumOf { dirSize(it) }
        val loader = Coil.imageLoader(context)
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
        for (dir in cacheDirs(context)) {
            dir.listFiles()?.forEach { it.deleteRecursively() }
        }
        val after = cacheDirs(context).sumOf { dirSize(it) }
        (before - after).coerceAtLeast(0)
    }

    private fun cacheDirs(context: Context): List<File> = listOf(
        File(context.cacheDir, "image_cache"),
        File(context.filesDir, "thumbs"),
        File(context.cacheDir, "scene_cache"),
    )

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0
        if (dir.isFile) return dir.length()
        return dir.listFiles()?.sumOf { dirSize(it) } ?: 0
    }

    /** human bytes for the Settings row — same units as the detail screen */
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.1f GB", mb / 1024.0)
    }
}
