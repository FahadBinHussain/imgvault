package com.imgvault.app.data.upload

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Log
import com.imgvault.app.core.crypto.VaultCrypto
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.core.terabox.TeraBoxUploader
import com.imgvault.app.data.GalleryRepository
import com.imgvault.app.data.ImgVaultException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.SecretKey

/**
 * The vault half of a queue upload (1.0.46) — the impure runner.
 *
 * The extension's `uploadVaultedDirectly` encrypts the file into an
 * IVG1 blob, uploads the opaque `.bin` to the vault blob hosts and
 * saves the row with the ciphertext metadata. This is the same flow,
 * with two Android differences:
 *
 * - the blob is encrypted STREAMING (8 MiB chunks straight to a temp
 *   file), never held whole in memory — a 100 MB video must not need
 *   a 100 MB heap. `VaultCrypto.encryptBlob` takes a ByteArray, so the
 *   chunk loop here mirrors its header + per-chunk `encryptRaw` calls
 *   instead of reusing it.
 * - the legs are fixed (TeraBox always, Telegram when a token + channel
 *   are set and the blob fits the 20 MB getFile cap — see
 *   [vaultUploadLegs]). Android has no uDrop/Filemoon uploaders, so
 *   there is no host picker for the vault legs.
 *
 * The preview snapshot mirrors the extension's upload-time snapshot
 * (480 px wide, JPEG 0.75, captured from the PLAINTEXT before
 * encryption) and is best-effort by design: a missing snapshot means
 * on-demand derivation later, never a failed upload.
 */
class VaultUploadRunner(
    private val context: Context,
    private val galleryRepository: GalleryRepository,
    private val teraBoxUploader: TeraBoxUploader,
    private val telegramUploader: TelegramUploader,
    private val settings: SettingsRepository,
    private val udropUploader: UDropUploader? = null,
) {
    private val tag = "ImgVault"

    suspend fun run(
        item: QueuedUpload,
        file: File,
        title: String,
        metadata: NewFileMetadata,
        masterKey: SecretKey,
        onProgress: suspend (percent: Int) -> Unit,
    ) {
        val uploadKind = uploadKindOf(item.mimeType, item.fileName)
        val isVideo = uploadKind == UploadKind.VIDEO
        val isAudio = uploadKind == UploadKind.AUDIO
        val kind = when (uploadKind) {
            UploadKind.VIDEO -> "video"
            UploadKind.AUDIO -> "audio"
            else -> "image"
        }
        val uploaded = encryptAndUploadBlob(
            file = file,
            tempName = "vault-upload-${item.id}",
            masterKey = masterKey,
            caption = title,
            selectedHosts = item.vaultHostKeys.ifEmpty { null },
            onProgress = onProgress,
        )
        if (uploaded.legFailures.isNotEmpty()) {
            Log.w(tag, "vault upload partial: " + uploaded.legFailures.joinToString("; "))
        }
        val opaqueName = uploaded.opaqueFileName
        val copies = uploaded.copies
        val probe = if (isVideo || isAudio) probeVideoMetadata(file) else null
        if (isVideo && probe == null) {
            Log.w(tag, "vault upload: video probe found no width/height/duration for ${file.name}")
        }
        val width = if (isVideo) probe?.width else metadata.width.takeIf { it > 0 }
        val height = if (isVideo) probe?.height else metadata.height.takeIf { it > 0 }
        val durationSec = probe?.durationSec
        // EXIF date beats mtime, same priority as the gallery insert
        val creationDate = metadata.creationDate.ifEmpty {
            Instant.ofEpochMilli(file.lastModified()).toString()
        }
        val metadataJson = buildVaultMetadataJson(
            kind = kind,
            isVideo = isVideo,
            isAudio = isAudio,
            fileName = item.fileName,
            fileType = item.mimeType,
            sourcePageUrl = metadata.sourcePageUrl,
            creationDate = creationDate,
            width = width,
            height = height,
            durationSec = durationSec,
            exifJson = metadata.exifJson,
            tags = item.tags,
        )
        val encryptedMetadata = VaultCrypto.encryptMetadata(masterKey, metadataJson)
        val payload = buildVaultEncryptedPayload(
            copies = copies,
            encryptedMetadata = encryptedMetadata,
            encryptedMimeType = "application/octet-stream",
            encryptedFileName = opaqueName,
        )
        val vaultedAt = Instant.now().toString()
        val extraJson = buildVaultedExtraJson(payload, vaultedAt)
        val id = "android-vault-${item.id}"
        galleryRepository.insertVaultedItem(
            id = id,
            kind = kind,
            isVideo = isVideo,
            opaqueFileName = opaqueName,
            plainSizeBytes = file.length(),
            creationDate = creationDate,
            durationSec = durationSec,
            extraJson = extraJson,
            sourcePageUrl = metadata.sourcePageUrl,
            collectionId = item.collectionId.ifBlank { null },
        )
        // Preview snapshot — best effort, never fails the upload.
        runCatching {
            captureVaultSnapshot(file, isVideo, masterKey)?.let { previewB64 ->
                galleryRepository.saveVaultPreview(id, previewB64)
            }
        }.onFailure { e ->
            Log.w(tag, "vault upload: preview snapshot skipped: ${e.message}")
        }
        onProgress(100)
        Log.d(tag, "vault upload done: $id (${copies.map { it.host }})")
    }

    /**
     * The shared encrypt + upload half: a plaintext file becomes an IVG1
     * blob on the vault hosts, and the caller decides what row that blob
     * belongs to. The queue upload ([run]) saves a NEW vault row for it;
     * the move-to-vault path re-encrypts an EXISTING gallery item's file
     * and updates that row instead — one encrypt path, two callers, never
     * a second copy of the chunk loop or the legs.
     */
    suspend fun encryptAndUploadBlob(
        file: File,
        tempName: String,
        masterKey: SecretKey,
        caption: String = "",
        /** picked vault hosts (parity #25); null = the old fixed legs */
        selectedHosts: List<String>? = null,
        onProgress: suspend (percent: Int) -> Unit,
    ): EncryptedBlobUpload {
        val token = settings.telegramBotToken?.trim().orEmpty()
        val channel = settings.telegramChannel?.trim().orEmpty()
        val opaqueName = randomHex(16) + ".bin"
        val tempFile = File(context.cacheDir, "$tempName.bin")
        try {
            onProgress(2)
            encryptFileToTemp(file, tempFile, masterKey) { done, total ->
                val pct = if (total > 0) ((done * 13) / total).toInt() else 0
                onProgress(2 + pct)
            }
            val encryptedSize = tempFile.length()
            val legs = if (selectedHosts == null) {
                vaultUploadLegs(token.isNotEmpty() && channel.isNotEmpty(), encryptedSize)
            } else {
                ProviderCatalog.normalizeVaultBlobHostKeys(selectedHosts)
            }
            // pre-flight (parity #25): a picked Telegram leg over
            // the Bot API read-back cap refuses BEFORE any byte
            // goes out, naming the cap — never a copy that can
            // upload but never read back.
            if ("telegram" in legs && encryptedSize > TELEGRAM_VAULT_MAX_BYTES) {
                throw ImgVaultException(
                    "Telegram cannot take this vault blob: encrypted size " +
                        "${com.imgvault.app.data.vault.formatVaultBytes(encryptedSize)} is over " +
                        "the ${com.imgvault.app.data.vault.formatVaultBytes(TELEGRAM_VAULT_MAX_BYTES)} " +
                        "Bot API read-back cap. Pick TeraBox or uDrop for this item.",
                )
            }
            Log.d(tag, "vault upload: ${file.name} -> $opaqueName (${encryptedSize}B) legs=$legs")
            val copies = mutableListOf<VaultBlobCopy>()
            val legFailures = mutableListOf<String>()
            for (leg in legs) {
                try {
                    copies += uploadLeg(leg, tempFile, opaqueName, caption, file, token, channel, onProgress)
                } catch (error: Exception) {
                    // partial success is first-class (parity #25):
                    // a failed leg is named, the copies that landed
                    // still save; only zero copies fails the move.
                    legFailures += "$leg: ${error.message ?: error::class.java.simpleName}"
                    Log.w(tag, "vault leg $leg failed: ${error.message}")
                }
            }
            if (copies.isEmpty()) {
                throw ImgVaultException(
                    "Vault upload failed on every picked host — " +
                        legFailures.joinToString("; ") + ". Nothing was saved.",
                )
            }
            return EncryptedBlobUpload(
                copies = copies,
                opaqueFileName = opaqueName,
                encryptedSize = encryptedSize,
                legFailures = legFailures,
            )
        } finally {
            tempFile.delete()
        }
    }

    /** one vault-blob host leg (parity #25) */
    private suspend fun uploadLeg(
        leg: String,
        tempFile: File,
        opaqueName: String,
        caption: String,
        plainFile: File,
        token: String,
        channel: String,
        onProgress: suspend (percent: Int) -> Unit,
    ): VaultBlobCopy = when (leg) {
        "terabox" -> {
            val result = teraBoxUploader.uploadFile(tempFile, opaqueName, onProgress = { uploaded, total ->
                val pct = if (total > 0) ((uploaded * 55) / total).toInt() else 0
                onProgress(15 + pct)
            })
            Log.d(tag, "vault upload: terabox copy at ${result.path} (fs_id ${result.fsId})")
            buildVaultBlobCopy(
                host = "terabox",
                watchUrl = "https://www.terabox.com/main?category=all&path=${result.path}",
                directUrl = result.dlink,
                fileId = result.fsId,
            )
        }
        "telegram" -> {
            if (token.isEmpty() || channel.isEmpty()) {
                throw ImgVaultException(
                    "no Telegram bot token + channel configured (add them in Settings)",
                )
            }
            val result = telegramUploader.uploadDocument(
                token = token,
                channelId = channel,
                file = tempFile,
                fileName = opaqueName,
                caption = caption.ifBlank { plainFile.name },
            ) { uploaded, total ->
                val pct = if (total > 0) ((uploaded * 20) / total).toInt() else 0
                onProgress(70 + pct)
            }
            Log.d(tag, "vault upload: telegram copy message ${result.messageId}")
            buildVaultBlobCopy(
                host = "telegram",
                watchUrl = "",
                directUrl = "",
                fileId = result.fileId,
                messageId = result.messageId.toString(),
            )
        }
        "udrop" -> {
            val uploader = udropUploader ?: UDropUploader(
                okhttp3.OkHttpClient(),
                settings.udropKey1.orEmpty(),
                settings.udropKey2.orEmpty(),
            )
            val result = uploader.uploadVideo(tempFile, opaqueName) { uploaded, total ->
                val pct = if (total > 0) ((uploaded * 55) / total).toInt() else 0
                onProgress(15 + pct)
            }
            Log.d(tag, "vault upload: udrop copy file ${result.fileId}")
            buildVaultBlobCopy(
                host = "udrop",
                watchUrl = result.watchUrl.ifEmpty { result.shortUrl },
                directUrl = result.directUrl,
                fileId = result.fileId,
            )
        }
        else -> throw ImgVaultException("Unknown vault host: $leg")
    }

    /**
     * The IVG1 write, streaming: header + one `encryptRaw` per 8 MiB
     * plaintext chunk, straight to disk. Same bytes as
     * `VaultCrypto.encryptBlob` would produce for the whole file —
     * the header carries the plaintext total, each chunk is
     * iv(12) || ciphertext || tag(16).
     */
    private suspend fun encryptFileToTemp(
        plain: File,
        dest: File,
        key: SecretKey,
        onChunk: suspend (doneBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val chunkSize = VaultCrypto.VAULT_CHUNK_SIZE
        val total = plain.length()
        val header = ByteArray(VaultCrypto.VAULT_HEADER_SIZE).also { buffer ->
            System.arraycopy("IVG1".toByteArray(Charsets.US_ASCII), 0, buffer, 0, 4)
            val view = java.nio.ByteBuffer.wrap(buffer).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            view.putLong(4, total)
            view.putInt(12, chunkSize)
        }
        FileInputStream(plain).use { input ->
            FileOutputStream(dest).use { output ->
                output.write(header)
                val buf = ByteArray(chunkSize)
                var done = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val chunk = if (read == buf.size) buf else buf.copyOf(read)
                    output.write(VaultCrypto.encryptRaw(key, chunk))
                    done += read
                    onChunk(done, total)
                }
                if (total == 0L) {
                    // an empty file is still one (empty) chunk — mirrors
                    // encryptBlob, so a 0-byte decrypt round-trips
                    output.write(VaultCrypto.encryptRaw(key, ByteArray(0)))
                }
            }
        }
    }

    /**
     * The upload-time preview: a 480 px JPEG (quality 75, the
     * extension's numbers), encrypted single-shot like the metadata.
     * Video takes the frame at 1s; images downscale the file itself.
     * Null when no frame can be captured — the caller treats that as
     * "no snapshot", never as a failure.
     *
     * Internal, not private: the move-to-vault path snapshots the
     * plaintext file it is about to encrypt with the same function —
     * one snapshot implementation, two callers.
     */
    internal fun captureVaultSnapshot(file: File, isVideo: Boolean, key: SecretKey): String? {
        val jpeg = try {
            if (isVideo) videoFrameJpeg(file) else imageDownscaleJpeg(file)
        } catch (e: Exception) {
            Log.w(tag, "vault upload: snapshot capture failed: ${e.message}")
            return null
        } ?: return null
        if (jpeg.isEmpty()) return null
        return try {
            Base64.getEncoder().encodeToString(VaultCrypto.encryptRaw(key, jpeg))
        } catch (e: Exception) {
            Log.w(tag, "vault upload: snapshot encrypt failed: ${e.message}")
            null
        }
    }

    private fun videoFrameJpeg(file: File): ByteArray? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val frame = retriever.getFrameAtTime(
                1_000_000,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: return null
            return bitmapToJpeg(scaleToWidth(frame, SNAPSHOT_WIDTH))
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun imageDownscaleJpeg(file: File): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > SNAPSHOT_WIDTH * 2) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(file.path, opts) ?: return null
        return bitmapToJpeg(scaleToWidth(bitmap, SNAPSHOT_WIDTH))
    }

    private fun scaleToWidth(bitmap: Bitmap, maxWidth: Int): Bitmap {
        if (bitmap.width <= maxWidth) return bitmap
        val h = (bitmap.height.toLong() * maxWidth / bitmap.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, maxWidth, h, true)
    }

    private fun bitmapToJpeg(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, SNAPSHOT_QUALITY, out)
        return out.toByteArray()
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** the extension's snapshot size: 480 px wide, JPEG quality 75 */
        private const val SNAPSHOT_WIDTH = 480
        private const val SNAPSHOT_QUALITY = 75
    }
}

/** what [VaultUploadRunner.encryptAndUploadBlob] leaves on the hosts */
data class EncryptedBlobUpload(
    val copies: List<VaultBlobCopy>,
    val opaqueFileName: String,
    val encryptedSize: Long,
    /** picked legs that failed while others landed — named, never silent */
    val legFailures: List<String> = emptyList(),
)
