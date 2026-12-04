package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import java.io.File
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * ImgBB image upload (1.0.46) — the extension's image host, a plain
 * base64 POST to `https://api.imgbb.com/1/upload?key=…`, no chunking,
 * no session. A port of `nextgen-extension/src/utils/uploaders.js`
 * `ImgbbUploader.upload`: the same form field (`image` = base64) and
 * the same answer fields (`url`, `delete_url`, `display_url`,
 * `thumb.url`). The key comes from Settings (SecureStore); the app
 * ships with zero secrets.
 *
 * The 32 MB cap is [IMGBB_MAX_BYTES] in the catalog
 * ([ProviderCatalog]) — the single source of truth for caps.
 */
data class ImgbbUploadResult(
    val url: String,
    val deleteUrl: String,
    val displayUrl: String,
    val thumbUrl: String,
)

/**
 * ImgBB image upload (1.0.46) — the extension's image host, a plain
 * base64 POST to `https://api.imgbb.com/1/upload?key=…`, no chunking,
 * no session. A port of `nextgen-extension/src/utils/uploaders.js`
 * `ImgbbUploader.upload`: the same form field (`image` = base64) and
 * the same answer fields (`url`, `delete_url`, `display_url`,
 * `thumb.url`). The key comes from Settings (SecureStore); the app
 * ships with zero secrets.
 *
 * Progress is coarse (0 → 100): the whole image posts in one
 * multipart call, like the extension — a few MB, seconds.
 */
class ImgbbUploader(private val http: OkHttpClient) {
    suspend fun uploadImage(
        apiKey: String,
        file: File,
        onProgress: suspend (uploaded: Long, total: Long) -> Unit = { _, _ -> },
    ): ImgbbUploadResult = withContext(Dispatchers.IO) {
        if (file.length() > IMGBB_MAX_BYTES) {
            throw ImgVaultException(
                "ImgBB rejects images over 32 MB — this file is " +
                    "${file.length() / (1024 * 1024)} MB. Pick TeraBox or Telegram instead.",
            )
        }
        val base64 = Base64.getEncoder().encodeToString(file.readBytes())
        val total = base64.length.toLong()
        onProgress(0, total)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", base64)
            .build()
        val url = "https://api.imgbb.com/1/upload".toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey).build()
        val request = Request.Builder().url(url).post(body).build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("ImgBB upload failed: HTTP ${resp.code}.")
            }
            onProgress(total, total)
            parseImgbbResponse(raw)
        }
    }
}

/** Parse an ImgBB /1/upload answer. Throws loudly on a failed or malformed one. */
fun parseImgbbResponse(raw: String): ImgbbUploadResult {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException("ImgBB upload failed: the server answered with something that is not JSON.")
    val success = root["success"]?.jsonPrimitive?.content == "true"
    if (!success) {
        val message = root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
            ?: root["error"]?.jsonPrimitive?.content
            ?: "Upload failed"
        throw ImgVaultException("ImgBB upload failed: $message")
    }
    val data = root["data"]?.jsonObject
        ?: throw ImgVaultException("ImgBB upload failed: the answer has no image data.")
    val url = data["url"]?.jsonPrimitive?.content.orEmpty()
    if (url.isBlank()) throw ImgVaultException("ImgBB upload failed: the answer has no image URL.")
    return ImgbbUploadResult(
        url = url,
        deleteUrl = data["delete_url"]?.jsonPrimitive?.content.orEmpty(),
        displayUrl = data["display_url"]?.jsonPrimitive?.content.orEmpty(),
        thumbUrl = data["thumb"]?.jsonObject?.get("url")?.jsonPrimitive?.content.orEmpty(),
    )
}
