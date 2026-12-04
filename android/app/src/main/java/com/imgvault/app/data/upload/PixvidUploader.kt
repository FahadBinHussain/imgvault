package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody

data class PixvidUploadResult(
    val url: String,
    val deleteUrl: String,
    val displayUrl: String,
)

/**
 * Pixvid image upload — a port of `nextgen-extension/src/utils/uploaders.js`
 * `PixvidUploader.upload`: a plain multipart POST to
 * `https://pixvid.org/api/1/upload`, form fields `source` (the file) +
 * `key`, answer `status_code` + `image.url` / `image.delete_url` /
 * `image.display_url`. The key comes from Settings (SecureStore); the app
 * ships with zero secrets, so a missing key fails loudly naming the
 * field instead of posting without one.
 *
 * No size cap is enforced here: neither the extension nor the shared
 * catalog (`packages/shared/providerCatalog.js`, `hostUploadLimits.js`)
 * documents one for Pixvid — only ImgBB's 32 MB and Telegram's caps
 * are documented — so an over-limit file is the server's loud
 * rejection, not a number invented on Android. If Pixvid ever publishes
 * a cap, add it here before the post, like `IMGBB_MAX_BYTES`.
 *
 * Progress is coarse (0 → 100): the whole image posts in one
 * multipart call, like the extension and like ImgBB on Android.
 */
class PixvidUploader(
    private val http: OkHttpClient,
    private val apiKey: String,
) {
    suspend fun uploadImage(
        file: File,
        fileName: String = "image.jpg",
        onProgress: suspend (uploaded: Long, total: Long) -> Unit = { _, _ -> },
    ): PixvidUploadResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            throw ImgVaultException("No Pixvid API key is configured — add it in Settings.")
        }
        val total = file.length()
        onProgress(0, total)
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('?')
            .ifBlank { "image.jpg" }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "source", cleanName,
                file.asRequestBody("application/octet-stream".toMediaType()),
            )
            .addFormDataPart("key", apiKey)
            .build()
        val request = Request.Builder()
            .url("https://pixvid.org/api/1/upload")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("Pixvid upload failed: HTTP ${resp.code}.")
            }
            onProgress(total, total)
            parsePixvidResponse(raw)
        }
    }
}

/** Parse a Pixvid /api/1/upload answer. Throws loudly on a failed or malformed one. */
fun parsePixvidResponse(raw: String): PixvidUploadResult {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException("Pixvid upload failed: the server answered with something that is not JSON.")
    val statusCode = root["status_code"]?.jsonPrimitive?.content.orEmpty()
    if (statusCode != "200") {
        val message = root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
            ?: root["error"]?.jsonPrimitive?.content
            ?: "Upload failed"
        throw ImgVaultException("Pixvid upload failed: $message")
    }
    val image = root["image"]?.jsonObject
        ?: throw ImgVaultException("Pixvid upload failed: the answer has no image data.")
    val url = image["url"]?.jsonPrimitive?.content.orEmpty()
    if (url.isBlank()) throw ImgVaultException("Pixvid upload failed: the answer has no image URL.")
    return PixvidUploadResult(
        url = url,
        deleteUrl = image["delete_url"]?.jsonPrimitive?.content.orEmpty(),
        displayUrl = image["display_url"]?.jsonPrimitive?.content.orEmpty(),
    )
}
