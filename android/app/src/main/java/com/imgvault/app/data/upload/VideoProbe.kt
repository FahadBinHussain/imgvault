package com.imgvault.app.data.upload

import android.media.MediaMetadataRetriever
import java.io.File

/** Width / height / duration off a video file's header. */
data class VideoProbe(
    val width: Int?,
    val height: Int?,
    val durationSec: Double?,
)

/**
 * Width / height / duration off a video file's header — the same probe
 * the vault path already ran (`VaultUploadRunner.probeVideo`), shared
 * so the gallery insert stores them too (1.0.50).
 *
 * Null when the file has no readable video header at all, or cannot be
 * read: a missing probe must never fail an upload — the caller stores
 * nulls and moves on. No `android.util.Log` call here: Log throws in JVM
 * unit tests, and this function is pinned there (`VideoProbeTest`) — the
 * caller logs.
 */
fun probeVideoMetadata(file: File): VideoProbe? = runCatching {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.path)
        val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
        val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
        val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        if (w == null && h == null && durMs == null) null
        else VideoProbe(w, h, durMs?.let { it / 1000.0 })
    } finally {
        runCatching { retriever.release() }
    }
}.getOrNull()
