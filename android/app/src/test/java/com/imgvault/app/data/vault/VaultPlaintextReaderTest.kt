package com.imgvault.app.data.vault

import com.imgvault.app.core.crypto.VaultCrypto
import java.io.ByteArrayOutputStream
import javax.crypto.spec.SecretKeySpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the ranged plaintext reads: a plaintext range maps to the IVG1
 * chunks it spans (including across chunk boundaries), a legacy
 * single-shot blob reads whole, and a host that answers 200 instead of
 * 206 fails loudly instead of downloading the whole blob in secret.
 * The "host" is an OkHttp interceptor serving an in-memory blob with
 * Range support — no network.
 */
class VaultPlaintextReaderTest {

    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    private fun plainBytes(size: Int): ByteArray =
        ByteArray(size) { (it * 31 % 251).toByte() }

    private fun rangeServingClient(blob: ByteArray, answer200ForRange: Boolean = false): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val range = request.header("Range")
                val code: Int
                val body: ByteArray
                val message: String
                if (range != null && range.startsWith("bytes=") && !answer200ForRange) {
                    val spec = range.removePrefix("bytes=").split("-")
                    val start = spec[0].toLong()
                    val end = spec.getOrNull(1)?.toLongOrNull() ?: (blob.size - 1).toLong()
                    val from = start.toInt()
                    val to = minOf(end + 1, blob.size.toLong()).toInt()
                    code = 206
                    body = blob.copyOfRange(from, to)
                    message = "Partial Content"
                } else {
                    code = 200
                    body = blob
                    message = "OK"
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(message)
                    .body(body.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()
    }

    @Test
    fun `readPlain returns the exact plaintext slice`() {
        val plain = plainBytes(1000)
        val blob = VaultCrypto.encryptBlob(key, plain)
        val reader = VaultPlaintextReader(rangeServingClient(blob), "https://example.com/blob.bin", key)
        assertEquals(1000L, reader.totalBytes)
        assertEquals(VaultCrypto.VAULT_CHUNK_SIZE, reader.chunkSize)
        assertArrayEquals(plain.copyOfRange(100, 200), reader.readPlain(100, 199))
    }

    @Test
    fun `readPlain spans a chunk boundary`() {
        // two chunks: the range starts in the first and ends in the second
        val plain = plainBytes(VaultCrypto.VAULT_CHUNK_SIZE + 500)
        val blob = VaultCrypto.encryptBlob(key, plain)
        val reader = VaultPlaintextReader(rangeServingClient(blob), "https://example.com/blob.bin", key)
        val start = VaultCrypto.VAULT_CHUNK_SIZE - 100L
        val end = VaultCrypto.VAULT_CHUNK_SIZE + 399L
        assertArrayEquals(plain.copyOfRange(start.toInt(), end.toInt() + 1), reader.readPlain(start, end))
    }

    @Test
    fun `readPlain rejects a range outside the blob`() {
        val plain = plainBytes(100)
        val blob = VaultCrypto.encryptBlob(key, plain)
        val reader = VaultPlaintextReader(rangeServingClient(blob), "https://example.com/blob.bin", key)
        assertThrows(IllegalArgumentException::class.java) { reader.readPlain(0, 100) }
        assertThrows(IllegalArgumentException::class.java) { reader.readPlain(-1, 10) }
    }

    @Test
    fun `legacy single-shot blob reads whole and serves slices`() {
        val plain = plainBytes(5000)
        val blob = VaultCrypto.encryptRaw(key, plain)
        val reader = VaultPlaintextReader(rangeServingClient(blob), "https://example.com/blob.bin", key)
        assertEquals(5000L, reader.totalBytes)
        assertEquals(0, reader.chunkSize)
        assertTrue(reader.isLegacy)
        assertArrayEquals(plain.copyOfRange(1000, 2000), reader.readPlain(1000, 1999))
    }

    @Test
    fun `a host that answers 200 to a Range read fails loudly`() {
        val plain = plainBytes(1000)
        val blob = VaultCrypto.encryptBlob(key, plain)
        val reader = VaultPlaintextReader(
            rangeServingClient(blob, answer200ForRange = true),
            "https://example.com/blob.bin",
            key,
        )
        assertThrows(Exception::class.java) { reader.totalBytes }
    }

    @Test
    fun `copyAllTo streams the whole plaintext without holding the blob`() {
        val plain = plainBytes(VaultCrypto.VAULT_CHUNK_SIZE + 100)
        val blob = VaultCrypto.encryptBlob(key, plain)
        val reader = VaultPlaintextReader(rangeServingClient(blob), "https://example.com/blob.bin", key)
        val out = ByteArrayOutputStream()
        reader.copyAllTo(out)
        assertArrayEquals(plain, out.toByteArray())
    }

    @Test
    fun `copyAllTo works for a legacy blob`() {
        val plain = plainBytes(3000)
        val blob = VaultCrypto.encryptRaw(key, plain)
        val reader = VaultPlaintextReader(rangeServingClient(blob), "https://example.com/blob.bin", key)
        val out = ByteArrayOutputStream()
        reader.copyAllTo(out)
        assertArrayEquals(plain, out.toByteArray())
    }
}
