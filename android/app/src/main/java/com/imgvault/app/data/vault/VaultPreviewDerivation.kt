package com.imgvault.app.data.vault

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Log
import com.imgvault.app.core.crypto.VaultCrypto
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.VaultItem
import com.imgvault.app.data.VaultRepository
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.crypto.SecretKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** a decoded frame: its luma score and the JPEG to store */
data class DecodedFrame(
    val meanLuma: Double,
    val sdLuma: Double,
    val jpeg: ByteArray,
) {
    /** usable when it is neither black (mean luma) nor a flat fade (luma stddev) */
    val usable: Boolean
        get() = meanLuma >= Mp4FrameLocator.MIN_MEAN_LUMA && sdLuma >= Mp4FrameLocator.MIN_LUMA_SD
}

/** decode one frame out of a tiny MP4 (or a truncated head window) — null when it cannot be decoded */
fun interface FrameDecoder {
    fun decode(mp4Bytes: ByteArray): DecodedFrame?
}

/** the derivation failed — the message always names what failed, never a bare "no preview" */
class VaultPreviewDerivationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Derive a thumbnail for an encrypted vault VIDEO that has no stored
 * preview — a port of the extension's `vaultPreview.js` `runExtraction`
 * (2.12.88), without the browser parts.
 *
 * The extension mounts a `<video>` on the streaming endpoint and seeks;
 * Android has no such element, so the same moov math lands here instead:
 * parse moov, locate the sync frame nearest the video middle, range-fetch
 * just that frame's bytes through [VaultPlaintextReader], rebuild a tiny
 * single-frame MP4 with [Mp4FrameLocator], decode it with
 * [MediaMetadataRetriever], and store the JPEG the same way stored
 * previews are stored (`public.media_item_previews`, `preview_encrypted`
 * — the same single-shot AES-GCM container as the metadata, via
 * [VaultCrypto.encryptRaw], the counterpart of `decryptPreviewBytes`).
 *
 * Derive ON DEMAND (when the tile needs it), never eagerly for the whole
 * vault. A failure is LOUD in the log and the tile keeps
 * `VaultPreview.Missing` — never a blank tile that looks like a bug, and
 * never a blocked vault list: [derive] returns null on failure, the
 * throwing half is [deriveOrThrow] for the tests.
 *
 * Images are NOT derived here: an image needs the whole plaintext to
 * decode, and vault images already get their snapshot at upload time
 * (`VaultUploadRunner`) — a vault image with no stored preview keeps
 * `Missing` until the extension derives one.
 *
 * The dependencies are functions, not repositories, so the derivation is
 * pinned by JVM unit tests with an in-memory range source and a stub
 * decoder — no vault key, no host, no Neon. Production wires the real
 * repositories through [fromRepositories].
 */
class VaultPreviewDeriver(
    private val masterKey: () -> SecretKey?,
    private val resolveVideoSource: suspend (VaultItem) -> VaultRepository.VaultVideoSource,
    private val savePreview: suspend (id: String, previewB64: String) -> Unit,
    private val frameDecoder: FrameDecoder,
    private val readerFactory: (blobUrl: String, key: SecretKey) -> PlaintextRangeSource,
) {
    private val tag = "ImgVault"

    companion object {
        fun fromRepositories(
            vaultRepository: VaultRepository,
            galleryRepository: GalleryRepository,
            http: OkHttpClient,
            cacheDir: File,
        ): VaultPreviewDeriver = VaultPreviewDeriver(
            masterKey = { vaultRepository.masterKey() },
            resolveVideoSource = { item -> vaultRepository.resolveVaultVideoSource(item) },
            savePreview = { id, b64 -> galleryRepository.saveVaultPreview(id, b64) },
            frameDecoder = AndroidFrameDecoder(cacheDir),
            readerFactory = { blobUrl, key -> VaultPlaintextReader(http, blobUrl, key) },
        )
    }

    /**
     * Derive the preview for one vault video, or null when it cannot be
     * derived. The failure is logged LOUDLY — the caller keeps `Missing`.
     */
    suspend fun derive(item: VaultItem): ByteArray? {
        return try {
            deriveOrThrow(item)
        } catch (error: Exception) {
            Log.w(tag, "vault preview derivation failed for ${item.id}: ${error.message}")
            null
        }
    }

    /**
     * The throwing half: parse moov, fetch the mid-frame, decode it,
     * store the encrypted preview, return the JPEG bytes.
     */
    suspend fun deriveOrThrow(item: VaultItem): ByteArray = withContext(Dispatchers.IO) {
        val key = masterKey()
            ?: throw VaultPreviewDerivationException(
                "The vault is locked — unlock it to derive this preview.",
            )
        val source = resolveVideoSource(item)
        val reader = readerFactory(source.blobUrl, key)
        val total = reader.totalBytes
        if (total <= 0) {
            throw VaultPreviewDerivationException("The vault blob has no plaintext size.")
        }
        val chunkSize = reader.chunkSize
        if (chunkSize == 0) {
            // Legacy single-shot blob: a full video decrypt is what the
            // extension deliberately skips (it blows up memory), so this
            // video keeps Missing until it is re-uploaded chunked.
            throw VaultPreviewDerivationException(
                "legacy (non-chunked) blob — single-frame preview unavailable",
            )
        }

        val headFirst = reader.readPlain(0, minOf(chunkSize.toLong(), total) - 1)
        val container = Mp4FrameLocator.detectContainer(headFirst)
        Log.d(tag, "vault preview: ${item.id} container=$container total=$total chunkSize=$chunkSize")
        if (container == "matroska") {
            return@withContext deriveMatroska(item, reader, key, total, chunkSize, headFirst)
        }
        if (container != "iso-bmff") {
            throw VaultPreviewDerivationException(
                "unsupported container \"$container\" — cannot locate a frame",
            )
        }

        val moovBytes = findMoovWindow(reader, total, chunkSize, item.id)
            ?: throw VaultPreviewDerivationException(
                "moov not found or did not fit in a 32MiB head/tail window — cannot locate a frame",
            )
        val moov = Mp4FrameLocator.findMoov(moovBytes)
            ?: throw VaultPreviewDerivationException("moov not found in the read window")
        if (Mp4FrameLocator.isFragmented(moovBytes, moov)) {
            // Fragmented MP4 (dash) stores samples in moof, not in moov's
            // stbl. The head window (moov + sidx + first moof/mdat) is
            // itself a valid truncated fMP4 — decode it directly.
            Log.d(tag, "vault preview: ${item.id} fragmented MP4 (mvex) — trying direct decode of head window")
            val frag = frameDecoder.decode(moovBytes)
                ?: throw VaultPreviewDerivationException(
                    "fragmented MP4: head window did not decode (unsupported fragmentation?)",
                )
            return@withContext storePreview(item, key, frag.jpeg)
        }

        var best: DecodedFrame? = null
        for (ratio in Mp4FrameLocator.CANDIDATE_RATIOS) {
            val info = Mp4FrameLocator.locateVideoFrame(moovBytes, ratio)
            if (info == null) {
                Log.w(tag, "vault preview: ${item.id} frame at ratio $ratio could not be located")
                continue
            }
            Log.d(tag, "vault preview: ${item.id} frame@$ratio -> offset ${info.offset} size ${info.size} (${info.width}x${info.height})")
            val frameBytes = reader.readPlain(info.offset, info.offset + info.size - 1)
            if (frameBytes.size != info.size) {
                Log.w(tag, "vault preview: ${item.id} frame range at ratio $ratio returned ${frameBytes.size}B, expected ${info.size}")
                continue
            }
            val mp4 = Mp4FrameLocator.buildSingleFrameMp4(info, frameBytes)
            val decoded = frameDecoder.decode(mp4) ?: continue
            if (best == null || decoded.sdLuma > best.sdLuma) best = decoded
            if (decoded.usable) break
        }

        val chosen = best
            ?: throw VaultPreviewDerivationException("no decodable frame at any candidate position")
        if (!chosen.usable) {
            Log.w(
                tag,
                "vault preview: ${item.id} all ${Mp4FrameLocator.CANDIDATE_RATIOS.size} candidates " +
                    "looked black/fade (mean ${chosen.meanLuma}, sd ${chosen.sdLuma}) — using the most detailed one",
            )
        }
        storePreview(item, key, chosen.jpeg)
    }

    /**
     * Matroska/WebM: the head window is a valid truncated prefix (EBML
     * header + SegmentInfo + Tracks + first clusters). Decode the head
     * window directly, growing it while it does not decode — bounded by
     * the same 32 MiB window as moov. The decoder only ever sees the
     * first frame of the prefix; a black first frame still scores, and
     * the most detailed decode wins.
     */
    private suspend fun deriveMatroska(
        item: VaultItem,
        reader: PlaintextRangeSource,
        key: SecretKey,
        total: Long,
        chunkSize: Int,
        headFirst: ByteArray,
    ): ByteArray {
        var head = headFirst
        var chunks = 1
        var best: DecodedFrame? = null
        while (true) {
            val decoded = frameDecoder.decode(head)
            if (decoded != null) {
                if (best == null || decoded.sdLuma > best.sdLuma) best = decoded
                if (decoded.usable) break
            }
            val next = chunks * 2
            if (next.toLong() * chunkSize > Mp4FrameLocator.MOOV_MAX_WINDOW_BYTES) break
            Log.d(tag, "vault preview: ${item.id} matroska head (${head.size}B) did not decode — growing to $next chunks")
            head = reader.readPlain(0, minOf(next.toLong() * chunkSize, total) - 1)
            chunks = next
        }
        val chosen = best
            ?: throw VaultPreviewDerivationException("matroska: head window did not decode (unsupported variants?)")
        if (!chosen.usable) {
            Log.w(
                tag,
                "vault preview: ${item.id} matroska candidates looked black/fade " +
                    "(mean ${chosen.meanLuma}, sd ${chosen.sdLuma}) — using the most detailed one",
            )
        }
        return storePreview(item, key, chosen.jpeg)
    }

    /**
     * moov sits near the start for faststart files, at the end otherwise.
     * Its size is not bounded by the chunk size, so the window GROWS until
     * moov fits completely: a window that cuts moov in half makes the box
     * walk read past the real tables into unrelated bytes and yields a
     * plausible-looking but GARBAGE sample size.
     */
    private fun findMoovWindow(
        reader: PlaintextRangeSource,
        total: Long,
        chunkSize: Int,
        itemId: String,
    ): ByteArray? {
        for (side in listOf("head", "tail")) {
            var windowChunks = 1
            while (windowChunks.toLong() * chunkSize <= Mp4FrameLocator.MOOV_MAX_WINDOW_BYTES) {
                val winLen = minOf(windowChunks.toLong() * chunkSize, total)
                val start = if (side == "head") 0L else maxOf(0L, total - winLen)
                val end = if (side == "head") winLen - 1 else total - 1
                val win = reader.readPlain(start, end)
                if (win.isEmpty()) {
                    throw VaultPreviewDerivationException("plaintext $side range returned no bytes")
                }
                val moov = Mp4FrameLocator.findMoov(win)
                if (moov != null && moov.off + moov.size <= win.size) {
                    Log.d(tag, "vault preview: $itemId moov found in $side ($windowChunks chunk(s), moov ${moov.size}B)")
                    return win
                }
                if (moov != null) {
                    // truncated: moov is real but bigger than the window so far. Grow.
                    Log.d(tag, "vault preview: $itemId moov in $side needs ${moov.size}B, window is ${win.size}B — growing")
                    windowChunks += 1
                    continue
                }
                // no moov at all in this window: for the head that means
                // moov-at-end (fall through to the tail side); for the tail
                // it means it is absent.
                break
            }
        }
        return null
    }

    /**
     * Store the JPEG the same way stored previews are stored — the same
     * single-shot AES-GCM container as the metadata
     * (`iv || ciphertext || tag`, base64), via [VaultCrypto.encryptRaw],
     * the counterpart of `decryptPreviewBytes`. A failed write is LOUD —
     * the tile already holds the local copy, so it never breaks the tile,
     * but a preview that never lands server-side re-derives forever.
     */
    private suspend fun storePreview(item: VaultItem, key: SecretKey, jpeg: ByteArray): ByteArray {
        require(jpeg.size >= 64) { "implausibly small preview payload (${jpeg.size}B)" }
        val b64 = Base64.getEncoder().encodeToString(VaultCrypto.encryptRaw(key, jpeg))
        try {
            savePreview(item.id, b64)
        } catch (error: Exception) {
            Log.w(tag, "vault preview: remote persist failed for ${item.id}: ${error.message}")
            throw VaultPreviewDerivationException("storing the derived preview failed: ${error.message}", error)
        }
        return jpeg
    }
}

/**
 * The production frame decoder: a tiny MP4 (or a truncated head window)
 * goes through [MediaMetadataRetriever] on a temp file, the frame is
 * scored at 48 px wide (the extension's `scoreFrame`, Rec.601 luma) and
 * the JPEG is 480 px wide, quality 75 (the extension's snapshot numbers).
 * Null when the bytes do not decode — the caller tries the next candidate.
 */
class AndroidFrameDecoder(private val cacheDir: File) : FrameDecoder {
    private val tag = "ImgVault"

    override fun decode(mp4Bytes: ByteArray): DecodedFrame? {
        val tmp = File.createTempFile("vault-preview-frame-", ".mp4", cacheDir)
        return try {
            tmp.writeBytes(mp4Bytes)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(tmp.path)
                val frame = retriever.getFrameAtTime(
                    0,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                ) ?: return null
                val (mean, sd) = scoreBitmap(frame)
                val jpeg = bitmapToJpeg(scaleToWidth(frame, THUMB_WIDTH), THUMB_QUALITY)
                DecodedFrame(mean, sd, jpeg)
            } finally {
                runCatching { retriever.release() }
            }
        } catch (error: Exception) {
            Log.w(tag, "vault preview: frame decode failed: ${error.message}")
            null
        } finally {
            tmp.delete()
        }
    }

    private fun scoreBitmap(bitmap: Bitmap): Pair<Double, Double> {
        val w = 48
        val h = maxOf(1, (w * bitmap.height / bitmap.width))
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        var sum = 0.0
        var sumSq = 0.0
        for (pixel in pixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val y = 0.299 * r + 0.587 * g + 0.114 * b
            sum += y
            sumSq += y * y
        }
        val n = pixels.size.toDouble()
        val mean = sum / n
        val sd = kotlin.math.sqrt(maxOf(0.0, sumSq / n - mean * mean))
        return mean to sd
    }

    private fun scaleToWidth(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val h = (bitmap.height.toLong() * maxWidth / bitmap.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, h, true)
    }

    private fun bitmapToJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private companion object {
        /** the extension's snapshot size: 480 px wide, JPEG quality 75 */
        const val THUMB_WIDTH = 480
        const val THUMB_QUALITY = 75
    }
}
