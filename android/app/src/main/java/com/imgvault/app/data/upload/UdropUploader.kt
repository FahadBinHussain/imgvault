package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody

data class UdropAuth(
    val accessToken: String,
    val accountId: String,
)

data class UdropUploadResult(
    val fileId: String,
    val fileName: String,
    val watchUrl: String,
    val shortUrl: String,
    val directUrl: String,
    val deleteUrl: String,
)

/** one file in a uDrop account listing (parity #15 Resolve) */
data class UdropListedFile(
    val fileId: String,
    val code: String,
    val name: String,
    val sizeBytes: Long?,
    val url: String,
    val folderName: String,
)

/** one uDrop folder in a listing — the recursion queue entry */
data class UdropListedFolder(
    val id: String,
    val name: String,
)

/**
 * uDrop video upload (API v2) — a port of
 * `nextgen-extension/src/utils/uploaders.js` `UDropUploader.upload`:
 * authorize (`POST /api/v2/authorize`, `key1` + `key2`) → upload
 * (`POST /api/v2/file/upload`, `upload_file` + `access_token` +
 * `account_id`) → direct URL (`POST /api/v2/file/download`, best
 * effort — a failed download step keeps the built direct URL, like the
 * extension). The keys come from Settings (SecureStore); the app ships
 * with zero secrets, so a missing key fails loudly naming the field
 * instead of posting without one.
 *
 * No size cap is enforced here: neither the extension nor the shared
 * catalog (`packages/shared/providerCatalog.js`, `hostUploadLimits.js`)
 * documents one for uDrop — only ImgBB's 32 MB and Telegram's caps
 * are documented — so an over-limit file is the server's loud
 * rejection, not a number invented on Android. If uDrop ever publishes
 * a cap, add it here before the post, like `IMGBB_MAX_BYTES`.
 *
 * Progress is coarse (0 → 100): the whole video posts in one
 * multipart call, like the extension.
 */
class UDropUploader(
    private val http: OkHttpClient,
    private val key1: String,
    private val key2: String,
) {
    /** Step 1: authorize with both keys, get the access token + account id. */
    suspend fun authorize(): UdropAuth = withContext(Dispatchers.IO) {
        requireKeys()
        val body = FormBody.Builder()
            .add("key1", key1)
            .add("key2", key2)
            .build()
        val request = Request.Builder()
            .url("https://www.udrop.com/api/v2/authorize")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("Failed to authorize with uDrop: HTTP ${resp.code}.")
            }
            parseUdropAuthorizeResponse(raw)
        }
    }

    /** Step 1 + 2 + 3: authorize, upload, direct URL. */
    suspend fun uploadVideo(
        file: File,
        fileName: String = "video.mp4",
        onProgress: suspend (uploaded: Long, total: Long) -> Unit = { _, _ -> },
    ): UdropUploadResult = withContext(Dispatchers.IO) {
        requireKeys()
        val auth = authorize()
        val total = file.length()
        onProgress(0, total)
        val cleanName = fileName.substringAfterLast('/').substringAfterLast('?')
            .ifBlank { "video.mp4" }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "upload_file", cleanName,
                file.asRequestBody("application/octet-stream".toMediaType()),
            )
            .addFormDataPart("access_token", auth.accessToken)
            .addFormDataPart("account_id", auth.accountId)
            .build()
        val request = Request.Builder()
            .url("https://www.udrop.com/api/v2/file/upload")
            .post(body)
            .build()
        val uploaded = http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("UDrop upload failed: HTTP ${resp.code}.")
            }
            onProgress(total, total)
            parseUdropUploadResponse(raw, cleanName)
        }
        val directUrl = runCatching { generateDownloadUrl(auth, uploaded.fileId) }
            .getOrNull().orEmpty().ifBlank { uploaded.directUrl }
        uploaded.copy(directUrl = directUrl)
    }

    /**
     * The signed download URL for a stored file id (parity #25/#27:
     * reading a uDrop vault blob back). Loud on missing keys / a
     * refused file — a read path must name why it cannot read.
     */
    suspend fun downloadUrlFor(fileId: String): String {
        requireKeys()
        if (fileId.isBlank()) {
            throw ImgVaultException("This uDrop copy has no file id stored — it cannot be read back.")
        }
        val auth = authorize()
        return generateDownloadUrl(auth, fileId)
            ?: throw ImgVaultException("uDrop refused a download URL for file $fileId.")
    }

    /** Step 3: the signed download URL for a file id — best effort, null on any failure. */
    private suspend fun generateDownloadUrl(auth: UdropAuth, fileId: String): String? {
        if (fileId.isBlank()) return null
        val body = FormBody.Builder()
            .add("access_token", auth.accessToken)
            .add("account_id", auth.accountId)
            .add("file_id", fileId)
            .build()
        val request = Request.Builder()
            .url("https://www.udrop.com/api/v2/file/download")
            .post(body)
            .build()
        return http.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val root = runCatching { Json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject }
                .getOrNull() ?: return@use null
            if (root["_status"]?.jsonPrimitive?.content != "success") return@use null
            root["data"]?.jsonObject?.get("download_url")?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() }
        }
    }

    /**
     * Delete one file by file id — port of `udropApi.deleteUdropFile`
     * (web twin `deleteUdropFile` in `web/src/lib/hostDeletes.js`):
     * authorize, then POST `/api/v2/file/delete` with the token,
     * account id and file_id; success is `_status` "success".
     * Anything else throws with the server's message — the trash
     * flow keeps the row then (fail-closed). Vault blobs delete
     * through this same call.
     */
    suspend fun deleteFile(fileId: String): Unit = withContext(Dispatchers.IO) {
        requireKeys()
        val auth = authorize()
        val body = FormBody.Builder()
            .add("access_token", auth.accessToken)
            .add("account_id", auth.accountId)
            .add("file_id", fileId)
            .build()
        val request = Request.Builder()
            .url("https://www.udrop.com/api/v2/file/delete")
            .post(body)
            .build()
        http.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ImgVaultException("uDrop delete failed: HTTP ${resp.code}.")
            }
            parseUdropDeleteResponse(raw)
        }
    }

    /**
     * Every file on the account, recursively (parity #15 Resolve) —
     * the extension's `listAllUdropFiles`: POST `/folder/listing`
     * per folder, BFS over subfolders, trash/deleted entries
     * dropped. Any folder failure THROWS: a partial listing would
     * report healthy files as broken, which is worse than a loud
     * error. The API takes no pagination params, so one answer per
     * folder is the whole folder as far as the API admits.
     */
    suspend fun listAllFiles(
        onProgress: (String) -> Unit = {},
    ): List<UdropListedFile> = withContext(Dispatchers.IO) {
        requireKeys()
        val auth = authorize()
        val all = mutableListOf<UdropListedFile>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue.addLast("" to "root")
        val visited = linkedSetOf<String>()
        while (queue.isNotEmpty()) {
            if (visited.size > MAX_LISTING_FOLDERS) {
                throw ImgVaultException(
                    "uDrop listing exceeded $MAX_LISTING_FOLDERS folders — " +
                        "refusing to report integrity from a truncated listing.",
                )
            }
            val (folderId, folderName) = queue.removeFirst()
            if (!visited.add(folderId)) continue
            onProgress("Listing uDrop folder $folderName… ${all.size} files so far")
            val body = FormBody.Builder()
                .add("access_token", auth.accessToken)
                .add("account_id", auth.accountId)
                .apply { if (folderId.isNotEmpty()) add("folder_id", folderId) }
                .build()
            val request = Request.Builder()
                .url("https://www.udrop.com/api/v2/folder/listing")
                .post(body)
                .build()
            val listing = http.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw ImgVaultException(
                        "uDrop folder/listing failed: HTTP ${resp.code}" +
                            if (folderId.isNotEmpty()) " (folder $folderId)" else "",
                    )
                }
                parseUdropFolderListing(raw, folderName)
            }
            all += listing.first
            for (folder in listing.second) {
                if (folder.id.isNotEmpty() && folder.id !in visited) {
                    queue.addLast(folder.id to folder.name)
                }
            }
        }
        all
    }

    private fun requireKeys() {
        if (key1.isBlank()) {
            throw ImgVaultException("No uDrop key 1 is configured — add it in Settings.")
        }
        if (key2.isBlank()) {
            throw ImgVaultException("No uDrop key 2 is configured — add it in Settings.")
        }
    }

    private companion object {
        const val MAX_LISTING_FOLDERS = 1000
    }
}

/**
 * Parse one uDrop `/folder/listing` answer into files + subfolders.
 * Throws loudly on a failed or malformed answer — Resolve must
 * never judge from a partial listing.
 */
fun parseUdropFolderListing(
    raw: String,
    folderName: String,
): Pair<List<UdropListedFile>, List<UdropListedFolder>> {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException(
            "uDrop folder/listing failed: the server answered with something that is not JSON.",
        )
    if (root["_status"]?.jsonPrimitive?.content != "success") {
        val message = root["response"]?.jsonPrimitive?.content.orEmpty()
            .ifBlank { root["msg"]?.jsonPrimitive?.content.orEmpty() }
            .ifBlank { root["message"]?.jsonPrimitive?.content.orEmpty() }
            .ifBlank { "listing failed" }
        throw ImgVaultException("uDrop folder/listing failed: $message")
    }
    val data = root["data"]?.jsonObject
        ?: throw ImgVaultException("uDrop folder/listing failed: the answer has no data.")
    fun text(obj: kotlinx.serialization.json.JsonObject, vararg keys: String): String {
        for (key in keys) {
            val value = obj[key]?.jsonPrimitive?.content.orEmpty().trim()
            if (value.isNotEmpty()) return value
        }
        return ""
    }
    val files = (data["files"]?.jsonArray ?: emptyList()).mapNotNull { element ->
        val file = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        val status = text(file, "status").lowercase()
        if (status == "trash" || status == "deleted") return@mapNotNull null
        val shortUrl = text(file, "short_url", "shortUrl")
        val url = text(file, "url", "watch_url", "watchUrl").ifBlank { shortUrl }
        UdropListedFile(
            fileId = text(file, "file_id", "id"),
            code = lastPathSegment(shortUrl).ifBlank { lastPathSegment(url) },
            name = text(file, "name", "filename", "file_name", "title"),
            sizeBytes = text(file, "size", "file_size", "filesize").toLongOrNull(),
            url = url,
            folderName = folderName,
        )
    }
    val folderArray = data["folders"]?.jsonArray
        ?: data["subFolders"]?.jsonArray
        ?: emptyList()
    val folders = folderArray.mapNotNull { element ->
        val folder = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        val id = text(folder, "id", "folder_id", "folderId")
        if (id.isEmpty()) return@mapNotNull null
        UdropListedFolder(
            id = id,
            name = text(folder, "name", "folder_name").ifBlank { id },
        )
    }
    return files to folders
}

/** Parse a uDrop /file/delete answer. Throws loudly unless _status is success. */
fun parseUdropDeleteResponse(raw: String) {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException(
            "uDrop delete failed: the server answered with something that is not JSON.",
        )
    if (root["_status"]?.jsonPrimitive?.content != "success") {
        val message = root["response"]?.jsonPrimitive?.content.orEmpty()
            .ifBlank { root["msg"]?.jsonPrimitive?.content.orEmpty() }
            .ifBlank { root["message"]?.jsonPrimitive?.content.orEmpty() }
            .ifBlank { "Delete failed" }
        throw ImgVaultException("uDrop delete failed: $message")
    }
}

/** Parse a uDrop /authorize answer. Throws loudly on a failed or malformed one. */
fun parseUdropAuthorizeResponse(raw: String): UdropAuth {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException(
            "Failed to authorize with uDrop: the server answered with something that is not JSON.",
        )
    val data = root["data"]?.jsonObject
    val token = data?.get("access_token")?.jsonPrimitive?.content.orEmpty()
    if (root["_status"]?.jsonPrimitive?.content != "success" || token.isBlank()) {
        val message = root["response"]?.jsonPrimitive?.content.orEmpty().ifBlank { "Authorization failed" }
        throw ImgVaultException("Failed to authorize with uDrop: $message")
    }
    return UdropAuth(
        accessToken = token,
        accountId = data?.get("account_id")?.jsonPrimitive?.content.orEmpty(),
    )
}

/** Parse a uDrop /file/upload answer. The direct URL is built from the short/watch URL code, like the extension. */
fun parseUdropUploadResponse(raw: String, fallbackFileName: String = "video.mp4"): UdropUploadResult {
    val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
        ?: throw ImgVaultException("UDrop upload failed: the server answered with something that is not JSON.")
    val data = root["data"]?.jsonArray
    if (root["_status"]?.jsonPrimitive?.content != "success" || data.isNullOrEmpty()) {
        val message = root["response"]?.jsonPrimitive?.content.orEmpty().ifBlank { "Upload failed" }
        throw ImgVaultException("UDrop upload failed: $message")
    }
    val fileData = data[0].jsonObject
    val fileId = fileData["file_id"]?.jsonPrimitive?.content.orEmpty()
    val name = fileData["name"]?.jsonPrimitive?.content.orEmpty().ifBlank { fallbackFileName }
    val watchUrl = fileData["url"]?.jsonPrimitive?.content.orEmpty()
    val shortUrl = fileData["short_url"]?.jsonPrimitive?.content.orEmpty()
    val directUrl = buildUdropDirectUrl(fileId, name, shortUrl, watchUrl).ifBlank { watchUrl }
    return UdropUploadResult(
        fileId = fileId,
        fileName = name,
        watchUrl = watchUrl,
        shortUrl = shortUrl,
        directUrl = directUrl,
        deleteUrl = fileData["delete_url"]?.jsonPrimitive?.content.orEmpty(),
    )
}

/**
 * The direct file URL (`https://www.udrop.com/file/<code>/<filename>`),
 * ported from `UDropUploader.buildDirectUrl`: the code comes from the
 * short URL's last path segment, else the watch URL's, else the file id.
 * Empty when there is no code at all.
 */
fun buildUdropDirectUrl(
    fileIdOrCode: String,
    filename: String,
    shortUrl: String = "",
    watchUrl: String = "",
): String {
    val safeFilename = filename.substringAfterLast('/').substringAfterLast('?')
        .ifBlank { "video.mp4" }
    var code = lastPathSegment(shortUrl).ifBlank { lastPathSegment(watchUrl) }
    if (code.isBlank()) code = fileIdOrCode
    if (code.isBlank()) return ""
    val encoded = java.net.URLEncoder.encode(safeFilename, "UTF-8").replace("+", "%20")
    return "https://www.udrop.com/file/$code/$encoded"
}

private fun lastPathSegment(url: String): String {
    if (url.isBlank()) return ""
    return runCatching {
        val path = java.net.URI(url).path.orEmpty()
        path.split('/').lastOrNull { it.isNotEmpty() }.orEmpty()
    }.getOrDefault("")
}
