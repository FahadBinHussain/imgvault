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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private const val TB_API_BASE = "https://dm.terabox.com"
private const val TB_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
private const val TB_UPLOAD_CHUNK_SIZE = 4 * 1024 * 1024
private const val TB_ABSENT_BLOCK_MD5 = "5910a591dd8fc18c32a8f3df4fdc1761"

/** everything the gallery row needs after a finished upload */
data class TeraBoxUploadResult(
    val path: String,
    val fsId: String,
    val dlink: String,
    val thumbUrl: String,
    val sizeBytes: Long,
)

/**
 * Upload a file to the TeraBox account - the PCS chunked protocol, ported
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
 * upload - no bytes are sent at all. Throws ImgVaultException with the
 * errno on any step, so the worker can fail loudly naming the step.
 */
class TeraBoxUploader(
    private val client: TeraBoxClient,
    private val http: OkHttpClient,
    /**
     * Labelled 2nd method (1.0.94): forced page-context renewal
     * (headless WebView) when a write op is rejected token-shaped
     * mid-batch. Null = no renewal leg wired; the retry then only
     * re-scrapes the jsToken over plain HTTP.
     */
    private val refreshSession: (suspend () -> Boolean)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val tag = "ImgVault"

    suspend fun uploadFile(
        localFile: File,
        remoteName: String,
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit,
    ): TeraBoxUploadResult {
        return withContext(Dispatchers.IO) {
            val cookie = client.sessionCookie()
                ?: throw ImgVaultException(
                    "TeraBox has no session cookie - log in to TeraBox in Settings first.",
                )
            var token = client.currentJsToken()
                ?: throw ImgVaultException(
                    "TeraBox has no jsToken - open the gallery once so the session refreshes, then retry.",
                )
            val size = localFile.length()
            val safeName = remoteName.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "upload" }
            val path = "/$safeName"
            val chunkSize = TB_UPLOAD_CHUNK_SIZE
            val chunkCount = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
            val dummyBlocks = List(chunkCount) { TB_ABSENT_BLOCK_MD5 }

            val pre = writeOpWithRetry("precreate", token, cookie) { tok ->
                apiPost(
                    "/api/precreate",
                    tok,
                    mapOf(
                        "path" to path,
                        "autoinit" to "1",
                        "target_path" to "/",
                        "block_list" to jsonStringList(dummyBlocks),
                        "local_mtime" to (System.currentTimeMillis() / 1000).toString(),
                        "file_limit_switch_v34" to "true",
                    ),
                    cookie,
                )
            }
            token = pre.second
            val preObj = pre.first
            val preErrno = preObj["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            if (preErrno != 0) {
                throw ImgVaultException(
                    "TeraBox precreate failed (errno $preErrno): " +
                        (preObj["errmsg"]?.jsonPrimitive?.content.orEmpty()),
                )
            }
            if (preObj["return_type"]?.jsonPrimitive?.content?.toIntOrNull() == 2) {
                // Rapid upload: the file already exists server-side.
                // precreate names its fs_id, so finishUpload can resolve
                // the dlink by path without a listing lookup.
                val existingFsId = preObj["fs_id"]?.jsonPrimitive?.content.orEmpty()
                return@withContext finishUpload(path, existingFsId, size)
            }
            val uploadId = preObj["uploadid"]?.jsonPrimitive?.content.orEmpty()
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
            val complete = blockList.map { it ?: TB_ABSENT_BLOCK_MD5 }
            if (complete.any { it == TB_ABSENT_BLOCK_MD5 }) {
                throw ImgVaultException("TeraBox upload left a chunk unconfirmed.")
            }

            val created = writeOpWithRetry("create", token, cookie) { tok ->
                apiPost(
                    "/api/create",
                    tok,
                    mapOf(
                        "path" to path,
                        "size" to size.toString(),
                        "uploadid" to uploadId,
                        "target_path" to "/",
                        "block_list" to jsonStringList(complete),
                        "local_mtime" to (System.currentTimeMillis() / 1000).toString(),
                    ),
                    cookie,
                    extraParams = mapOf("isdir" to "0", "rtype" to "1"),
                )
            }.first
            val createErrno = created["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            if (createErrno != 0) {
                throw ImgVaultException(
                    "TeraBox create failed (errno $createErrno): " +
                        (created["errmsg"]?.jsonPrimitive?.content.orEmpty()),
                )
            }
            val createdPath = created["path"]?.jsonPrimitive?.content?.ifBlank { path } ?: path
            val createdFsId = created["fs_id"]?.jsonPrimitive?.content.orEmpty()
            finishUpload(createdPath, createdFsId, size)
        }
    }

    /**
     * One write op (precreate/create) with bounded recovery (1.0.94,
     * user bug: a batch upload died at precreate and the row just
     * said FAILED): a token-shaped rejection renews the page
     * context once — labelled `[terabox-token-refresh]` — and
     * retries the leg; a transient shape (no answer, system busy)
     * retries with backoff. Anything else returns as-is for the
     * caller to fail loudly with the errno. Returns the answer and
     * the jsToken that produced it, so create reuses a renewed one.
     */
    private suspend fun writeOpWithRetry(
        op: String,
        token: String,
        cookie: String,
        call: suspend (String) -> JsonObject?,
    ): Pair<JsonObject, String> {
        var tok = token
        var refreshed = false
        var transientTries = 0
        while (true) {
            val answer = call(tok)
            val errno = answer?.get("errno")?.jsonPrimitive?.content?.toIntOrNull()
            val errmsg = answer?.get("errmsg")?.jsonPrimitive?.content.orEmpty()
            when (teraBoxWriteRetry(answer != null, errno, errmsg)) {
                TeraBoxWriteRetry.NONE ->
                    return (answer ?: throw ImgVaultException("TeraBox $op got no answer.")) to tok
                TeraBoxWriteRetry.REFRESH_TOKEN -> {
                    if (refreshed) {
                        return (answer ?: throw ImgVaultException("TeraBox $op got no answer.")) to tok
                    }
                    refreshed = true
                    Log.w(
                        tag,
                        "terabox $op rejected token-shaped (errno $errno) — " +
                            "[terabox-token-refresh] renewing page context and retrying once",
                    )
                    val renewed = runCatching { refreshSession?.invoke() ?: false }
                        .onFailure { Log.w(tag, "terabox token refresh failed: ${it.message}") }
                        .getOrDefault(false)
                    tok = client.currentJsToken() ?: tok
                    if (!renewed) {
                        // 2nd leg of the same labelled method: plain
                        // HTTP re-scrape with the session cookie.
                        tok = client.forceFreshJsToken() ?: tok
                    }
                }
                TeraBoxWriteRetry.TRANSIENT -> {
                    if (transientTries >= 2) {
                        return (answer ?: throw ImgVaultException("TeraBox $op got no answer.")) to tok
                    }
                    transientTries++
                    Log.w(
                        tag,
                        "terabox $op transient failure (errno $errno) — " +
                            "retry $transientTries/2 after backoff",
                    )
                    delay(1500L * transientTries)
                }
            }
        }
    }

    private suspend fun finishUpload(path: String, fsId: String, size: Long): TeraBoxUploadResult {
        // Resolve the dlink + thumbnail by PATH, not through the root
        // listing: the file we just created is often not in the listing
        // yet, and a listing lookup returns an empty dlink — the gallery
        // tile then shows the broken placeholder (1.0.39). The fs_id
        // comes from the create response when present; the listing is
        // only the fallback when create did not return one.
        val (dlink, thumb) = client.fileLinks(path)
        val resolvedFsId = fsId.ifEmpty {
            client.listRootFiles().firstOrNull { it.path == path }?.fsId.orEmpty()
        }
        if (dlink.isEmpty()) {
            Log.w(tag, "terabox upload: filemetas returned no dlink for $path")
        }
        return TeraBoxUploadResult(
            path = path, fsId = resolvedFsId, dlink = dlink, thumbUrl = thumb, sizeBytes = size,
        )
    }

    private suspend fun locateUploadHost(cookie: String): String {
        return withContext(Dispatchers.IO) {
            for (host in listOf("dm-data.terabox.com", "d.terabox.com")) {
                val req = Request.Builder()
                    .url("https://$host/rest/2.0/pcs/file?method=locateupload")
                    .header("Cookie", cookie)
                    .header("User-Agent", TB_USER_AGENT)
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
    }

    private suspend fun uploadChunk(
        host: String,
        path: String,
        uploadId: String,
        partSeq: Int,
        bytes: ByteArray,
        filename: String,
        cookie: String,
    ): String {
        return withContext(Dispatchers.IO) {
            val qp = queryString(
                "method" to "upload",
                "path" to path,
                "uploadid" to uploadId,
                "partseq" to partSeq.toString(),
                "app_id" to "250528",
                "web" to "1",
                "channel" to "dubox",
                "clienttype" to "0",
            )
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
                        .header("User-Agent", TB_USER_AGENT)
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
    }

    private suspend fun apiPost(
        pathname: String,
        token: String?,
        fields: Map<String, String>,
        cookie: String,
        extraParams: Map<String, String> = emptyMap(),
    ): JsonObject? {
        return withContext(Dispatchers.IO) {
            val url = apiUrl(pathname, token, extraParams)
            val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
            val req = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "$TB_API_BASE/")
                .header("User-Agent", TB_USER_AGENT)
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
    }

    private fun apiUrl(pathname: String, jsToken: String?, params: Map<String, String>): String {
        // Write ops need the page-context bdstoken + dp-logid alongside the
        // jsToken (1.0.38): /api/list works with jsToken alone, precreate
        // and create reject calls without bdstoken (errno 4000023).
        val bdstoken = client.currentBdstoken()
        val dpLogid = client.currentDpLogid()
        val base = listOf(
            "app_id" to "250528",
            "web" to "1",
            "channel" to "dubox",
            "clienttype" to "0",
        ) + (if (!jsToken.isNullOrEmpty()) listOf("jsToken" to jsToken) else emptyList()) +
            (if (bdstoken.isNotEmpty()) listOf("bdstoken" to bdstoken) else emptyList()) +
            (if (dpLogid.isNotEmpty()) listOf("dp-logid" to dpLogid) else emptyList()) +
            params.entries.map { it.key to it.value }
        return "$TB_API_BASE$pathname?" + queryString(*base.toTypedArray())
    }

    private fun queryString(vararg pairs: Pair<String, String>): String {
        return pairs.joinToString("&") { pair ->
            URLEncoder.encode(pair.first, "UTF-8") + "=" + URLEncoder.encode(pair.second, "UTF-8")
        }
    }

    private fun jsonStringList(values: List<String>): String {
        return values.joinToString(prefix = "[", postfix = "]", separator = ",") { value ->
            "\"" + value + "\""
        }
    }
}

/** how a failed TeraBox write op may recover (1.0.94) */
enum class TeraBoxWriteRetry { NONE, REFRESH_TOKEN, TRANSIENT }

/**
 * Classify a precreate/create answer. Token-shaped: errno -6
 * (bdstoken missing/invalid) and 4000023 (need verify — the page
 * context went stale mid-batch), or an errmsg naming the token /
 * login. Transient: no answer at all, errno -1, or a system-busy
 * errmsg. Everything else (quota, name, size) is permanent and
 * must fail loudly at once, never spin.
 */
fun teraBoxWriteRetry(answered: Boolean, errno: Int?, errmsg: String): TeraBoxWriteRetry {
    if (!answered) return TeraBoxWriteRetry.TRANSIENT
    if (errno == 0) return TeraBoxWriteRetry.NONE
    val msg = errmsg.lowercase()
    if (errno == -6 || errno == 4000023 ||
        "token" in msg || "login" in msg || "verify" in msg
    ) {
        return TeraBoxWriteRetry.REFRESH_TOKEN
    }
    if (errno == -1 || "busy" in msg || "try again" in msg || "timeout" in msg) {
        return TeraBoxWriteRetry.TRANSIENT
    }
    return TeraBoxWriteRetry.NONE
}
