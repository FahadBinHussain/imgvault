package com.imgvault.app.data.upload

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Hashes for the duplicate check — the same three hashes the extension
 * computes (`duplicate-detector.js`):
 *
 * - SHA-256 of the whole file (exact duplicates, images and videos).
 * - pHash: the extension's "legacy pHash" is a 32x32 average-threshold
 *   hash (NOT a true DCT pHash) — 1024 bits, threshold 100.
 * - aHash: 8x8 average hash — 64 bits, threshold 15.
 * - dHash: 9x8 horizontal-gradient hash — 64 bits, threshold 20.
 *
 * Grayscale uses the same weights as the extension (0.299 / 0.587 /
 * 0.114). Videos get SHA-256 only — the extension never perceptual-hashes
 * a video either.
 *
 * Runs on Dispatchers.IO (the worker) — Bitmap decode must never run on
 * the main thread. A file that will not decode (corrupt image) returns
 * null for the visual hashes instead of failing the upload: the exact
 * SHA-256 and video rules still apply, and the skip is logged loudly.
 */
data class ImageHashes(
    val pHash: String,
    val aHash: String,
    val dHash: String,
    val width: Int,
    val height: Int,
)

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
        val buffer = ByteArray(8192)
        var read: Int
        while (input.read(buffer).also { read = it } != -1) {
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun imageHashes(file: File): ImageHashes? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) {
        Log.w("ImgVault", "duplicate check: cannot read dimensions of ${file.name}, skipping visual hashes")
        return null
    }
    // Decode once at a small size — 64px on the long edge is plenty for
    // a 32x32 / 9x8 hash and keeps memory flat on big photos.
    val sample = maxOf(1, maxOf(width, height) / 64)
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts)
        ?: run {
            Log.w("ImgVault", "duplicate check: cannot decode ${file.name}, skipping visual hashes")
            return null
        }
    return try {
        val pHash = averageHash(bitmap, 32, 32)
        val aHash = averageHash(bitmap, 8, 8)
        val dHash = differenceHash(bitmap)
        ImageHashes(pHash, aHash, dHash, width, height)
    } finally {
        bitmap.recycle()
    }
}

private fun grayscale(bitmap: Bitmap, targetWidth: Int, targetHeight: Int): IntArray {
    val scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
    val out = IntArray(targetWidth * targetHeight)
    try {
        val pixels = IntArray(targetWidth * targetHeight)
        scaled.getPixels(pixels, 0, targetWidth, 0, 0, targetWidth, targetHeight)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            out[i] = ((0.299 * r) + (0.587 * g) + (0.114 * b)).toInt()
        }
    } finally {
        if (scaled != bitmap) scaled.recycle()
    }
    return out
}

private fun averageHash(bitmap: Bitmap, w: Int, h: Int): String {
    val gray = grayscale(bitmap, w, h)
    val avg = gray.average()
    return gray.joinToString("") { if (it > avg) "1" else "0" }
}

private fun differenceHash(bitmap: Bitmap): String {
    val gray = grayscale(bitmap, 9, 8)
    val sb = StringBuilder(64)
    for (row in 0 until 8) {
        for (col in 0 until 8) {
            val idx = row * 9 + col
            sb.append(if (gray[idx] < gray[idx + 1]) '1' else '0')
        }
    }
    return sb.toString()
}
