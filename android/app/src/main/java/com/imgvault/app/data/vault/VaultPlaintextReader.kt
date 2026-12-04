package com.imgvault.app.data.vault

import com.imgvault.app.core.crypto.VaultCrypto
import com.imgvault.app.data.ImgVaultException
import java.io.OutputStream
import javax.crypto.SecretKey
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Plaintext byte ranges out of an encrypted vault blob, without holding
 * the blob in memory.
 *
 * The blob on the host is encrypted (IVG1: a 16-byte header, then 8 MiB
 * chunks of iv || ciphertext || tag). A plaintext range is translated
 * into the encrypted chunks it spans — the same span math as
 * [com.imgvault.app.data.VaultBlobDataSource] — fetched with one HTTP
 * Range request per chunk and decrypted with the existing
 * [VaultCrypto] primitives. The crypto is NOT reimplemented here.
 *
 * A legacy single-shot blob (no IVG1 header, `iv || ciphertext || tag`)
 * has no chunk layout to stream from, so it is downloaded and decrypted
 * once into memory and served from there — a legacy blob is small, and
 * this keeps the reader working for items encrypted before the chunked
 * format. The preview derivation refuses legacy VIDEO blobs anyway (a
 * full video decrypt is what the extension deliberately skips), but the
 * move-out path streams through here for both shapes.
 */
interface PlaintextRangeSource {
    /** plaintext size in bytes */
    val totalBytes: Long

    /** the IVG1 chunk size, or 0 for a legacy single-shot blob */
    val chunkSize: Int

    /** exactly bytes [start, endInclusive] of PLAINTEXT — never more, never less */
    fun readPlain(start: Long, endInclusive: Long): ByteArray
}

/** something went wrong reading a vault blob's plaintext — always names what failed */
class VaultPlaintextException(message: String, cause: Throwable? = null) : Exception(message, cause)

class VaultPlaintextReader(
    private val http: OkHttpClient,
    private val blobUrl: String,
    private val key: SecretKey,
) : PlaintextRangeSource {

    private var layout: VaultCrypto.ChunkLayout? = null
    private var legacyPlain: ByteArray? = null
    private var total: Long = -1

    /** the last decrypted chunk, kept so a read never re-downloads it */
    private var cachedChunkIndex: Int = -1
    private var cachedChunkPlain: ByteArray? = null

    override val totalBytes: Long
        get() {
            ensureOpen()
            return total
        }

    override val chunkSize: Int
        get() {
            ensureOpen()
            return layout?.chunkSize ?: 0
        }

    /** true when the blob is a legacy single-shot (no IVG1 header) */
    val isLegacy: Boolean
        get() {
            ensureOpen()
            return legacyPlain != null
        }

    private fun ensureOpen() {
        if (total >= 0) return
        val first = fetchEncryptedRange(0, (VaultCrypto.VAULT_HEADER_SIZE - 1).toLong())
        val parsed = VaultCrypto.parseVaultBlobHeader(first)
        if (parsed == null) {
            legacyPlain = VaultCrypto.decryptRaw(key, fetchAll())
            total = legacyPlain!!.size.toLong()
        } else {
            layout = VaultCrypto.getVaultChunkLayout(parsed.total, parsed.chunkSize)
            total = parsed.total
        }
    }

    override fun readPlain(start: Long, endInclusive: Long): ByteArray {
        ensureOpen()
        require(start >= 0 && endInclusive >= start && endInclusive < total) {
            "plaintext range [$start, $endInclusive] is outside a $total-byte blob"
        }
        val legacy = legacyPlain
        if (legacy != null) {
            return legacy.copyOfRange(start.toInt(), (endInclusive + 1).toInt())
        }
        val lay = layout ?: throw VaultPlaintextException("The vault blob is not open.")
        val out = ByteArray((endInclusive - start + 1).toInt())
        var copied = 0
        val firstChunk = (start / lay.chunkSize).toInt()
        val lastChunk = (endInclusive / lay.chunkSize).toInt()
        var chunkPlainStart = firstChunk.toLong() * lay.chunkSize
        for (chunk in firstChunk..lastChunk) {
            val plain = if (chunk == cachedChunkIndex && cachedChunkPlain != null) {
                cachedChunkPlain!!
            } else {
                val encStart = lay.encryptedChunkOffset(chunk)
                val encEnd = encStart + lay.encryptedChunkLength(chunk) - 1
                val encryptedChunk = fetchEncryptedRange(encStart, encEnd)
                VaultCrypto.decryptEncryptedChunk(key, encryptedChunk).also {
                    cachedChunkIndex = chunk
                    cachedChunkPlain = it
                }
            }
            val sliceStart = maxOf(start, chunkPlainStart)
            val sliceEnd = minOf(endInclusive + 1, chunkPlainStart + plain.size)
            val sliceLength = (sliceEnd - sliceStart).toInt()
            if (sliceLength > 0) {
                plain.copyInto(
                    out,
                    copied,
                    (sliceStart - chunkPlainStart).toInt(),
                    (sliceStart - chunkPlainStart).toInt() + sliceLength,
                )
                copied += sliceLength
            }
            chunkPlainStart += lay.chunkSize
        }
        if (copied != out.size) {
            throw VaultPlaintextException(
                "plaintext range [$start, $endInclusive] decoded $copied bytes, expected ${out.size}",
            )
        }
        return out
    }

    /**
     * Stream the whole plaintext into [out], one chunk at a time — the
     * phone never holds the decrypted blob in memory. The move-out path
     * writes a 700 MB video to a temp file this way.
     */
    fun copyAllTo(out: OutputStream) {
        ensureOpen()
        val legacy = legacyPlain
        if (legacy != null) {
            out.write(legacy)
            return
        }
        val lay = layout ?: throw VaultPlaintextException("The vault blob is not open.")
        val step = lay.chunkSize.toLong()
        var pos = 0L
        while (pos < total) {
            val end = minOf(pos + step, total) - 1
            out.write(readPlain(pos, end))
            pos = end + 1
        }
    }

    /** fetch exactly bytes [start, endInclusive] of the ENCRYPTED blob — the host must answer 206 */
    private fun fetchEncryptedRange(start: Long, endInclusive: Long): ByteArray {
        val request = Request.Builder()
            .url(blobUrl)
            .header("Range", "bytes=$start-$endInclusive")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code != 206) {
                throw ImgVaultException(
                    "GET $blobUrl with Range bytes=$start-$endInclusive returned " +
                        "HTTP ${response.code} — the host must support ranged reads.",
                )
            }
            val body = response.body ?: throw ImgVaultException("GET $blobUrl returned no body")
            val bytes = body.bytes()
            val expected = (endInclusive - start + 1).toInt()
            if (bytes.size != expected) {
                throw ImgVaultException(
                    "GET $blobUrl with Range bytes=$start-$endInclusive returned " +
                        "${bytes.size} bytes, expected $expected — the download is incomplete.",
                )
            }
            return bytes
        }
    }

    /** the whole blob — only for a legacy single-shot blob, which has no chunks */
    private fun fetchAll(): ByteArray {
        val request = Request.Builder().url(blobUrl).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw ImgVaultException("GET $blobUrl failed (HTTP ${response.code})")
            }
            val body = response.body ?: throw ImgVaultException("GET $blobUrl returned no body")
            return body.bytes()
        }
    }
}
