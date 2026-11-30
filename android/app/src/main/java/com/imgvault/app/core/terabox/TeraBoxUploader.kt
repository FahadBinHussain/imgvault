package com.imgvault.app.core.terabox

import android.util.Log
import com.imgvault.app.data.ImgVaultException
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Upload a file to the TeraBox account — the PCS chunked protocol, ported
 * from the extension's TeraBoxUploader
 * (`nextgen-extension/src/utils/uploaders.js`):
 *
 *   precreate (block list of "absent" md5s) -> locateupload (the chunk
 *   host) -> superfile2 (one 4 MB chunk at a time, each returns its md5)
 *   -> create (finalise with the real md5 list) -> filemetas (fresh dlink
 *   + thumbs).
 *
 * No resume in V1: a failed upload is retried whole by WorkManager and
 * the queue keeps the file, so nothing is lost. A file that already
 * exists server-side (`return_type == 2` on precreate) is a rapid
 * upload — no bytes are sent at all. Throws ImgVaultException with the
 * errno on any step, so the worker can fail loudly naming the step.
 *
 * Lives in its own file (not inside TeraBoxClient) so the read client
 * stays untouched — the session (cookie + jsToken) is the only thing it
 * borrows from the client.
 */
class TeraBoxUploader(
    private val client: TeraBoxClient,
    private val http: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val tag = "ImgVault"

    /** everything the gallery row needs after a finished upload */
    data class UploadResult(
        val path: String,
        val fsId: String,
        val dlink: String,
        val thumbUrl: String,
        val sizeBytes: Long,
    )

    suspend fun uploadFile(
        localFile: File,
        remoteName: String,
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): UploadResult = withContext(Dispatchers.IO) {
        val cookie = client.sessionCookie()
            ?: throw ImgVaultException(
                "TeraBox has no session cookie - log in to TeraBox in Settings first.",
            )
        val token = client.currentJsToken()
            ?: throw ImgVaultException(
                "TeraBox has no jsToken - open the gallery once so the session refreshes, then retry.",
            )
        val size = localFile.length()
        val safeName = remoteName.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "upload" }
        val path = "/$safeName"
        val chunkSize = UPLOAD_CHUNK_SIZE
        val chunkCount = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
        val dummyBlocks = List(chunkCount) { ABSENT_BLOCK_MD5 }

        val pre = apiPost(
            "/api/precreate",
            token,
            mapOf(
                "path" to path,
                "autoinit" to "1",
                "target_path" to "/",
                "block_list" to jsonArrayOfStrings(dummyBlocks),
                "local_mtime" to (System.currentTimeMillis() / 1000).toString(),
                "file_limit_switch_v34" to "true",
            ),
            cookie,
        ) ?: throw ImgVaultException("TeraBox precreate got no answer.")
        val preErrno = pre["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
        if (preErrno != 0) {
            throw ImgVaultException(
                "TeraBox precreate failed (errno $preErrno): " +
                    (pre["errmsg"]?.jsonPrimitive?.content.orEmpty()),
            )
        }
        if (pre["return_type"]?.jsonPrimitive?.content?.toIntOrNull() == 2) {
            return@withContext finishUpload(path, size)
        }
        val uploadId = pre["uploadid"]?.jsonPrimitive?.content.orEmpty()
        if (uploadId.isEmpty()) {
            throw ImgVaultException("TeraBox precreate returned no uploadid.")
        }

        val host = locateUploadHost(cookie)
        val blockList = arrayOfNulls<String>(chunkCount)
        var uploaded = 0L
        FileInputStream(localFile).use { input ->
            val buf = ByteArray(chunkSize)
            for (part in 0 until chunkCount) {
                var read = 0
                while (read < chunkSize) {
                    val n = input.read(buf, read, chunkSize - read)
                    if (n < 0) break
                    read += n
                }
                if (read <= 0) break
                val md5 = uploadChunk(host, path, uploadId, part, buf.copyOf(read), safeName, cookie)
                blockList[part] = md5
                uploaded += read
                onProgress(uploaded, size)
            }
        }
        val complete = blockList.map { it ?: ABSENT_BLOCK_MD5 }
        if (complete.any { it == ABSENT_BLOCK_MD5 }) {
            throw ImgVaultException("TeraBox upload left a chunk unconfirmed.")
        }

        val created = apiPost(
            "/api/create",
            token,
            mapOf(
                "path" to path,
                "size" to size.toString(),
                "uploadid" to uploadId,
                "target_path" to "/",
                "block_list" to jsonArrayOfStrings(complete),
                "local_mtime" to (System.currentTimeMillis() / 1000).toString(),
            ),
            cookie,
            extraParams = mapOf("isdir" to "0", "rtype" to "1"),
        ) ?: throw ImgVaultException("TeraBox create got no answer.")
        val createErrno = created["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
        if (createErrno != 0) {
            throw ImgVaultException(
                "TeraBox create failed (errno $createErrno): " +
                    (created["errmsg"]?.jsonPrimitive?.content.orEmpty()),
            )
        }
        val createdPath = created["path"]?.jsonPrimitive?.content?.ifBlank { path } ?: path
        finishUpload(createdPath, size)
    }

    /** dlink + thumb for a file that now exists on the account */
    private suspend fun finishUpload(path: String, size: Long): UploadResult {
        val files = client.listRootFiles()
        val fsId = files.firstOrNull { it.path == path }?.fsId.orEmpty()
        val dlink = if (fsId.isNotEmpty()) client.resolveDlink(fsId, "").orEmpty() else ""
        val thumb = if (fsId.isNotEmpty()) client.resolveThumbnail(fsId).orEmpty() else ""
        return UploadResult(path = path, fsId = fsId, dlink = dlink, thumbUrl = thumb, sizeBytes = size)
    }

    /** the chunk-upload host: dm-data first, d as the fallback (same as the extension) */
    private suspend fun locateUploadHost(cookie: String): String = withContext(Dispatchers.IO) {
        for (host in listOf("dm-data.terabox.com", "d.terabox.com")) {
            val req = Request.Builder()
                .url("https://$host/rest/2.0/pcs/file?method=locateupload")
                .header("Cookie", cookie)
                .header("User-Agent", USER_AGENT)
                .build()
            val body = runCatching {
                http.newCall(req).execute().use { it.body?.string().orEmpty() }
            }.getOrNull().orEmpty()
            val found = runCatching {
                json.parseToJsonElement(body).jsonObject["host"]?.jsonPrimitive?.content.orEmpty()
            }.getOrNull().orEmpty()
            if (found.isNotEmpty()) return@withContext found
        }
        throw ImgVaultException("TeraBox locateupload returned no upload host.")
    }

    /** one 4 MB chunk to superfile2; returns the chunk's md5 (retried twice) */
    private suspend fun uploadChunk(
        host: String,
        path: String,
        uploadId: String,
        partSeq: Int,
        bytes: ByteArray,
        filename: String,
        cookie: String,
    ): String = withContext(Dispatchers.IO) {
        val qp = buildString {
            fun add(key: String, value: String) {
                if (isNotEmpty()) append('&')
                append(URLEncoder.encode(key, "UTF-8"))
                append('=')
                append(URLEncoder.encode(value, "UTF-8"))
            }
            add("method", "upload")
            add("path", path)
            add("uploadid", uploadId)
            add("partseq", partSeq.toString())
            add("app_id", "250528")
            add("web", "1")
            add("channel", "dubox")
            add("clienttype", "0")
        }
        val url = "https://$host/rest/2.0/pcs/superfile2?$qp"
        var lastError: Exception? = null
        for (attempt in 0..2) {
            try {
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file", filename,
                        bytes.toRequestBody("application/octet-stream".toMediaType()),
                    )
                    .build()
                val req = Request.Builder()
                    .url(url)
                    .header("Cookie", cookie)
                    .header("User-Agent", USER_AGENT)
                    .post(body)
                    .build()
                val respBody = http.newCall(req).execute().use { it.body?.string().orEmpty() }
                val obj = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
                val md5 = obj?.get("md5")?.jsonPrimitive?.content.orEmpty()
                if (md5.isNotEmpty()) return@withContext md5
                lastError = ImgVaultException(
                    "TeraBox chunk $partSeq upload failed: ${respBody.take(200)}",
                )
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < 2) delay(1000L * (attempt + 1))
        }
        throw lastError ?: ImgVaultException("TeraBox chunk $partSeq upload failed.")
    }

    /** POST a form to a /api/* endpoint (jsToken in the query, cookie in the header) */
    private suspend fun apiPost(
        pathname: String,
        token: String?,
        fields: Map<String, String>,
        cookie: String,
        extraParams: Map<String, String> = emptyMap(),
    ): kotlinx.serialization.json.JsonObject? = withContext(Dispatchers.IO) {
        val url = apiUrl(pathname, token, extraParams)
        val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        val req = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "$API_BASE/")
            .header("User-Agent", USER_AGENT)
            .header("X-Requested-With", "XMLHttpRequest")
            .post(form)
            .build()
        try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(tag, "terabox api POST $pathname HTTP ${resp.code}: ${body.take(120)}")
                    return@withContext null
                }
                runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            }
        } catch (e: Exception) {
            Log.w(tag, "terabox api POST $pathname failed: ${e.message}")
            null
        }
    }

    private fun apiUrl(pathname: String, jsToken: String?, params: Map<String, String>): String {
        val qp = StringBuilder()
        fun add(key: String, value: String) {
            if (qp.isNotEmpty()) qp.append('&')
            qp.append(URLEncoder.encode(key, "UTF-8"))
            qp.append('=')
            qp.append(URLEncoder.encode(value, "UTF-8"))
        }
        add("app_id", "250528")
        add("web", "1")
        add("channel", "dubox")
        add("clienttype", "0")
        if (!jsToken.isNullOrEmpty()) add("jsToken", jsToken)
        params.forEach { (k, v) -> add(k, v) }
        return "$API_BASE$pathname?$qp"
    }

    /** a JSON array of strings, built by hand (no serializer import needed) */
    private fun jsonArrayOfStrings(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ",") { "\"$it\"" }

    companion object {
        private const val API_BASE = "https://dm.terabox.com"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        /** 4 MB chunks - the extension's TeraBoxUploader chunk size */
        private const val UPLOAD_CHUNK_SIZE = 4 * 1024 * 1024

        /** the md5 the PCS API uses as the "this block is absent" sentinel */
        private const val ABSENT_BLOCK_MD5 = "5910a591dd8fc18c32a8f3df4fdc1761"
    }
}
