package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody

data class FilemoonUploadResult(
    val filecode: String,
    val fileName: String,
    val watchUrl: String,
    val directUrl: String,
)

/** one file in a Filemoon account listing (parity #15 Resolve) */
data class FilemoonListedFile(
    val filecode: String,
    val name: String,
    val sizeBytes: Long?,
)

/** one `/file/list` page: its files plus the reported account total */
data class FilemoonListPage(
    val files: List<FilemoonListedFile>,
    val reportedTotal: Int?,
)

/**
 * Filemoon video upload — a port of `nextgen-extension/src/utils/uploaders.js`
 * `FilemoonUploader.upload`: two steps, GET
 * `https://api.byse.sx/upload/server?key=…` for the upload server, then a
 * multipart POST of `file` + `key` to that server. The answer's
 * `files[0].filecode` builds the watch URL
 * (`https://filemoon.sx/d/<filecode>`) and the direct URL
 * (`https://filemoon.sx/e/<filecode>`). The key comes from Settings
 * (SecureStore); the app ships with zero secrets, so a missing key fails
 * loudly naming the field instead of posting without one.
 *
 * No size cap is enforced here: neither the extension nor the shared
 * catalog (`packages/shared/providerCatalog.js`, `hostUploadLimits.js`)
 * documents one for Filemoon — only ImgBB's 32 MB and Telegram's caps
 * are documented. Filemoon rejects over-long videos server-side (the
 * rejection arrives AS the status, `'0:0:0:video is too long'`, and is
 * kept verbatim in the error, like the extension) — that is the
 * server's loud rejection, not a number invented on Android.
 *
 * The user's Filemoon account is DISABLED (restore appeal pending), so
 * no live upload is ever attempted from this build — the code is the
 * port, the account is not exercised.
 *
 * Progress is coarse (0 → 100): the whole video posts in one
 * multipart call, like the extension.
 */
class FilemoonUploader(
    private val http: OkHttpClient,
    private val apiKey: String,
) {
    /** Step 1: the upload server for this key. */
    suspend fun getUploadServer(): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            throw ImgVaultException("No Filemoon API key is configured — add it in Settings.")
        }
        val url = "https://api.byse.sx/upload/server".toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey).build()
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("Failed to get Filemoon upload server: HTTP ${resp.code}.")
            }
            parseFilemoonServerResponse(raw)
        }
    }

    /** Step 1 + step 2: server lookup, then the video POST. */
    suspend fun uploadVideo(
        file: File,
        fileName: String = "video.mp4",
        onProgress: suspend (uploaded: Long, total: Long) -> Unit = { _, _ -> },
    ): FilemoonUploadResult = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            throw ImgVaultException("No Filemoon API key is configured — add it in Settings.")
        }
        val uploadServerUrl = getUploadServer()
        val total = file.length()
        onProgress(0, total)
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('?')
            .ifBlank { "video.mp4" }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "file", cleanName,
                file.asRequestBody("application/octet-stream".toMediaType()),
            )
            .addFormDataPart("key", apiKey)
            .build()
        val request = Request.Builder().url(uploadServerUrl).post(body).build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("Filemoon upload failed: HTTP ${resp.code}.")
            }
            onProgress(total, total)
            parseFilemoonUploadResponse(raw)
        }
    }

    /**
     * Delete one file by filecode — port of `filemoonApi.deleteFilemoonFile`
     * (web twin `deleteFilemoonFile` in `web/src/lib/hostDeletes.js`):
     * GET `https://api.byse.sx/file/delete?key=…&file_code=…`, success is
     * `status` 200 in the JSON. Anything else throws with the server's
     * message — the trash flow keeps the row then (fail-closed).
     */
    /**
     * Every file on the account (parity #15 Resolve) — the
     * extension's `listAllFilemoonFiles`: GET `/file/list` at 100
     * per page, paginated by `results_total`. A listing failure
     * THROWS; per-file probing is not a fallback, the check either
     * has the full account list or reports nothing. When the total
     * is absent, pages continue until a short page — an account at
     * an exact multiple of 100 must not truncate silently (the
     * extension's known trap, closed here).
     */
    suspend fun listAllFiles(
        onProgress: (String) -> Unit = {},
    ): List<FilemoonListedFile> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            throw ImgVaultException("No Filemoon API key is configured — add it in Settings.")
        }
        val all = mutableListOf<FilemoonListedFile>()
        var page = 1
        while (true) {
            if (page > MAX_LISTING_PAGES) {
                throw ImgVaultException(
                    "Filemoon listing exceeded $MAX_LISTING_PAGES pages — " +
                        "refusing to report integrity from a truncated listing.",
                )
            }
            onProgress("Listing Filemoon page $page… ${all.size} files so far")
            val url = "https://api.byse.sx/file/list".toHttpUrl().newBuilder()
                .addQueryParameter("key", apiKey)
                .addQueryParameter("per_page", LISTING_PAGE_SIZE.toString())
                .addQueryParameter("page", page.toString())
                .build()
            val request = Request.Builder().url(url).build()
            val parsed = http.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw ImgVaultException("Filemoon /file/list failed: HTTP ${resp.code}.")
                }
                parseFilemoonListPage(raw)
            }
            all += parsed.files
            val total = parsed.reportedTotal
            if (parsed.files.size < LISTING_PAGE_SIZE) break
            if (total != null && all.size >= total) break
            page++
        }
        all
    }

    suspend fun deleteFile(filecode: String): Unit = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            throw ImgVaultException("No Filemoon API key is configured — add it in Settings.")
        }
        val url = "https://api.byse.sx/file/delete".toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey)
            .addQueryParameter("file_code", filecode)
            .build()
        val request = Request.Builder().url(url).build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("Filemoon delete failed: HTTP ${resp.code}.")
            }
            parseFilemoonDeleteResponse(raw)
        }
    }
}

private const val LISTING_PAGE_SIZE = 100
private const val MAX_LISTING_PAGES = 1000

/**
 * Parse one Filemoon `/file/list` page. Throws loudly on a failed
 * or malformed answer. The total rides `results_total` (the old
 * extension code read `.total`, which the API never sends, and
 * pagination stopped at page 1).
 */
fun parseFilemoonListPage(raw: String): FilemoonListPage {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException(
            "Filemoon /file/list failed: the server answered with something that is not JSON.",
        )
    val status = root["status"]?.jsonPrimitive?.content.orEmpty()
    if (status != "200") {
        val message = root["msg"]?.jsonPrimitive?.content.orEmpty()
            .ifBlank { "Filemoon API error (status $status)" }
        throw ImgVaultException("Filemoon /file/list failed: $message")
    }
    val result = root["result"]?.jsonObject
        ?: throw ImgVaultException("Filemoon /file/list failed: the answer has no result.")
    fun text(obj: kotlinx.serialization.json.JsonObject, vararg keys: String): String {
        for (key in keys) {
            val value = obj[key]?.jsonPrimitive?.content.orEmpty().trim()
            if (value.isNotEmpty()) return value
        }
        return ""
    }
    val files = (result["files"]?.jsonArray ?: emptyList()).mapNotNull { element ->
        val file = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        val code = text(file, "file_code", "filecode")
        if (code.isEmpty()) return@mapNotNull null
        FilemoonListedFile(
            filecode = code,
            name = text(file, "file_title", "title", "name", "filename", "file_name"),
            sizeBytes = text(file, "file_size", "size").toLongOrNull(),
        )
    }
    val total = text(result, "results_total", "total").toIntOrNull()
    return FilemoonListPage(files = files, reportedTotal = total)
}

/** Parse a Filemoon /file/delete answer. Throws loudly unless status is 200. */
fun parseFilemoonDeleteResponse(raw: String) {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException(
            "Filemoon delete failed: the server answered with something that is not JSON.",
        )
    val status = root["status"]?.jsonPrimitive?.content.orEmpty()
    if (status != "200") {
        val message = root["msg"]?.jsonPrimitive?.content.orEmpty()
            .ifBlank { "Delete failed (status $status)" }
        throw ImgVaultException("Filemoon delete failed: $message")
    }
}

/** Parse a Filemoon /upload/server answer into the server URL. Throws loudly. */
fun parseFilemoonServerResponse(raw: String): String {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException(
            "Failed to get Filemoon upload server: the server answered with something that is not JSON.",
        )
    val status = root["status"]?.jsonPrimitive?.content.orEmpty()
    val server = root["result"]?.jsonPrimitive?.content.orEmpty()
    if (status != "200" || server.isBlank()) {
        val message = root["msg"]?.jsonPrimitive?.content.orEmpty().ifBlank { "Failed to get upload server" }
        throw ImgVaultException("Failed to get Filemoon upload server: $message")
    }
    return server
}

/** Parse a Filemoon upload answer into watch + direct URLs. Throws loudly. */
fun parseFilemoonUploadResponse(raw: String): FilemoonUploadResult {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException("Filemoon upload failed: the server answered with something that is not JSON.")
    val status = root["status"]?.jsonPrimitive?.content
    val files = root["files"]?.jsonArray
    if (status != "200" || files.isNullOrEmpty()) {
        // Keep the raw API status in the error: filemoon reports the
        // duration rejection AS the status ('0:0:0:video is too long')
        // with no msg, so dropping it would turn a permanent rejection
        // into a generic 'Upload failed'. (A 200 with no files still
        // falls through to 'Upload failed'.)
        val rawStatus = if (status != "200" && status != null) status else ""
        val message = root["msg"]?.jsonPrimitive?.content
            ?: root["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
            ?: rawStatus.ifBlank { "Upload failed" }
        throw ImgVaultException("Filemoon upload failed: $message")
    }
    val fileData = files[0].jsonObject
    val filecode = fileData["filecode"]?.jsonPrimitive?.content.orEmpty()
    if (filecode.isBlank()) {
        throw ImgVaultException("Filemoon upload failed: the answer has no filecode.")
    }
    return FilemoonUploadResult(
        filecode = filecode,
        fileName = fileData["filename"]?.jsonPrimitive?.content.orEmpty(),
        watchUrl = "https://filemoon.sx/d/$filecode",
        directUrl = "https://filemoon.sx/e/$filecode",
    )
}
