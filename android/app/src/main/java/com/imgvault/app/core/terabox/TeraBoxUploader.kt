package com.imgvault.app.core.terabox

import android.util.Log
import com.imgvault.app.data.ImgVaultException
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import okhttp3.Call
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

private const val TB_API_BASE = "https://dm.terabox.com"
private const val TB_WWW_BASE = "https://www.terabox.com"

/** no byte/phase progress for this long = stalled leg, abort + retry (1.0.95) */
const val TB_STALL_TIMEOUT_MS = 60_000L

/** hard cap for the small API calls (precreate/create/locateupload) */
private const val TB_API_CALL_TIMEOUT_SEC = 45L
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

    // Upload-path timeouts (1.0.95): the shared client allows a 120s
    // read, so a hung superfile2 sat at 0% for minutes across chunk
    // retries. Writes must keep draining (30s), answers must start
    // within 60s; the stall watchdog below governs the whole leg.
    private val uploadHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // One upload at a time per uploader: watchdog state below is
    // per-call, and parallel queue items must not cross-cancel.
    private val uploadMutex = Mutex()

    // Stall-watchdog state for the in-flight uploadFile call.
    private val lastProgressMs = AtomicLong(0L)
    private val uploadedBytesState = AtomicLong(0L)
    private val phaseState = AtomicReference("")
    private val activeCall = AtomicReference<Call?>(null)
    private val stalled = AtomicBoolean(false)
    private var totalBytesState = 0L

    private fun markProgress() {
        lastProgressMs.set(System.currentTimeMillis())
    }

    private suspend fun setPhase(phase: String, onPhase: suspend (String) -> Unit) {
        phaseState.set(phase)
        markProgress()
        runCatching { onPhase(phase) }
    }

    private fun stallException(): ImgVaultException {
        val total = totalBytesState
        val pct = if (total > 0) (uploadedBytesState.get() * 100 / total).toInt() else 0
        return ImgVaultException(
            "TeraBox upload stalled at $pct% — no progress for " +
                "${TB_STALL_TIMEOUT_MS / 1000}s during ${phaseState.get().ifBlank { "upload" }}.",
        )
    }

    /** execute with the watchdog able to cancel; stall beats the IO error */
    private fun executeTracked(call: Call, callTimeoutSec: Long? = null): okhttp3.Response {
        if (callTimeoutSec != null) {
            call.timeout().timeout(callTimeoutSec, TimeUnit.SECONDS)
        }
        activeCall.set(call)
        try {
            return call.execute()
        } catch (e: Exception) {
            if (stalled.get()) throw stallException()
            throw e
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    suspend fun uploadFile(
        localFile: File,
        remoteName: String,
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit,
        onPhase: suspend (String) -> Unit = {},
    ): TeraBoxUploadResult = uploadMutex.withLock {
        withContext(Dispatchers.IO) {
            coroutineScope {
            stalled.set(false)
            uploadedBytesState.set(0L)
            totalBytesState = localFile.length()
            markProgress()
            // Stall watchdog + byte-progress pump (1.0.95): progress
            // used to fire only after a whole 4 MB chunk, so a 1.9 MB
            // file showed 0% for its entire upload and a hung chunk
            // showed 0% for minutes. The counting body feeds bytes
            // here; no movement for TB_STALL_TIMEOUT_MS cancels the
            // in-flight call and the leg fails naming the stall.
            val watchdog = launch {
                var reported = -1L
                while (isActive) {
                    delay(500L)
                    val uploaded = uploadedBytesState.get()
                    if (uploaded != reported) {
                        reported = uploaded
                        runCatching { onProgress(uploaded, totalBytesState) }
                    }
                    if (teraBoxStalled(lastProgressMs.get(), System.currentTimeMillis())) {
                        stalled.set(true)
                        Log.w(tag, "terabox upload stalled in ${phaseState.get()} — cancelling call")
                        activeCall.get()?.cancel()
                        break
                    }
                }
            }
            try {
                uploadFileInner(localFile, remoteName, onPhase)
            } finally {
                watchdog.cancel()
            }
            }
        }
    }

    private suspend fun uploadFileInner(
        localFile: File,
        remoteName: String,
        onPhase: suspend (String) -> Unit,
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
            val safeName = sanitizeTeraBoxFileName(remoteName)
            if (safeName != remoteName) {
                Log.i(tag, "terabox upload name sanitized: '$remoteName' -> '$safeName'")
            }
            val path = "/$safeName"
            val chunkSize = TB_UPLOAD_CHUNK_SIZE
            val chunkCount = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
            val dummyBlocks = List(chunkCount) { TB_ABSENT_BLOCK_MD5 }

            setPhase("Preparing TeraBox upload", onPhase)
            val pre = writeOpWithRetry("precreate", token, cookie, onPhase) { tok, base ->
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
                    base = base,
                )
            }
            token = pre.second
            val preObj = pre.first
            val preErrno = preObj["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            if (preErrno != 0) {
                throw ImgVaultException(
                    teraBoxWriteError(
                        "precreate", preErrno,
                        preObj["errmsg"]?.jsonPrimitive?.content.orEmpty(),
                    ),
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

            setPhase("Finding TeraBox upload host", onPhase)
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
                    setPhase("Uploading chunk ${part + 1}/$chunkCount to TeraBox", onPhase)
                    val md5 = uploadChunk(
                        host, path, uploadId, part, buf.copyOf(read), safeName, cookie,
                        uploadedBefore = uploaded,
                    )
                    blockList[part] = md5
                    uploaded += read
                    uploadedBytesState.set(uploaded)
                    markProgress()
                }
            }
            val complete = blockList.map { it ?: TB_ABSENT_BLOCK_MD5 }
            if (complete.any { it == TB_ABSENT_BLOCK_MD5 }) {
                throw ImgVaultException("TeraBox upload left a chunk unconfirmed.")
            }

            setPhase("Finalizing on TeraBox", onPhase)
            val created = writeOpWithRetry("create", token, cookie, onPhase) { tok, base ->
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
                    base = base,
                )
            }.first
            val createErrno = created["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            if (createErrno != 0) {
                throw ImgVaultException(
                    teraBoxWriteError(
                        "create", createErrno,
                        created["errmsg"]?.jsonPrimitive?.content.orEmpty(),
                    ),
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
        onPhase: suspend (String) -> Unit = {},
        call: suspend (String, String) -> JsonObject?,
    ): Pair<JsonObject, String> {
        var tok = token
        var base = TB_API_BASE
        var refreshed = false
        var triedWww = false
        var transientTries = 0
        while (true) {
            if (stalled.get()) throw stallException()
            val answer = call(tok, base)
            val errno = answer?.get("errno")?.jsonPrimitive?.content?.toIntOrNull()
            val errmsg = answer?.get("errmsg")?.jsonPrimitive?.content.orEmpty()
            when (teraBoxWriteRetry(answer != null, errno, errmsg)) {
                TeraBoxWriteRetry.NONE ->
                    return (answer ?: throw ImgVaultException("TeraBox $op got no answer.")) to tok
                TeraBoxWriteRetry.REFRESH_TOKEN -> {
                    if (!refreshed) {
                        refreshed = true
                        Log.w(
                            tag,
                            "terabox $op rejected token-shaped (errno $errno) — " +
                                "[terabox-token-refresh] renewing page context and retrying once",
                        )
                        setPhase("Refreshing TeraBox session", onPhase)
                        val renewed = runCatching { refreshSession?.invoke() ?: false }
                            .onFailure { Log.w(tag, "terabox token refresh failed: ${it.message}") }
                            .getOrDefault(false)
                        tok = client.currentJsToken() ?: tok
                        if (!renewed) {
                            // 2nd leg of the same labelled method: plain
                            // HTTP re-scrape with the session cookie.
                            tok = client.forceFreshJsToken() ?: tok
                        }
                        markProgress()
                    } else if (!triedWww) {
                        // Extension parity (1.0.95): dm still rejecting
                        // token-shaped after renewal — the extension
                        // retries the same op on www.terabox.com
                        // before calling it a verification wall.
                        triedWww = true
                        base = TB_WWW_BASE
                        Log.w(
                            tag,
                            "terabox $op still token-shaped (errno $errno) after refresh — " +
                                "[terabox-www-base] retrying on www.terabox.com",
                        )
                        markProgress()
                    } else {
                        return (answer ?: throw ImgVaultException("TeraBox $op got no answer.")) to tok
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
                    markProgress()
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
                    executeTracked(uploadHttp.newCall(req), TB_API_CALL_TIMEOUT_SEC)
                        .use { it.body?.string().orEmpty() }
                }.getOrElse { if (stalled.get()) throw stallException() else "" }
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
        uploadedBefore: Long = 0L,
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
                    val body = CountingRequestBody(
                        MultipartBody.Builder()
                            .setType(MultipartBody.FORM)
                            .addFormDataPart(
                                "file", filename,
                                bytes.toRequestBody("application/octet-stream".toMediaType()),
                            )
                            .build(),
                    ) { written ->
                        // multipart framing inflates the count a
                        // little; clamp to the chunk's real bytes
                        uploadedBytesState.set(
                            uploadedBefore + minOf(written, bytes.size.toLong()),
                        )
                        markProgress()
                    }
                    val req = Request.Builder()
                        .url(url)
                        .header("Cookie", cookie)
                        .header("User-Agent", TB_USER_AGENT)
                        .post(body)
                        .build()
                    val respBody = executeTracked(uploadHttp.newCall(req))
                        .use { it.body?.string().orEmpty() }
                    val obj = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
                    val md5 = obj?.get("md5")?.jsonPrimitive?.content.orEmpty()
                    if (md5.isNotEmpty()) return@withContext md5
                    lastError = ImgVaultException(
                        "TeraBox chunk $partSeq upload failed: ${respBody.take(200)}",
                    )
                } catch (e: Exception) {
                    if (stalled.get()) throw stallException()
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
        base: String = TB_API_BASE,
    ): JsonObject? {
        return withContext(Dispatchers.IO) {
            val url = apiUrl(pathname, token, extraParams, base)
            val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
            val req = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "$base/")
                .header("User-Agent", TB_USER_AGENT)
                .header("X-Requested-With", "XMLHttpRequest")
                .post(form)
                .build()
            try {
                executeTracked(uploadHttp.newCall(req), TB_API_CALL_TIMEOUT_SEC).use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        Log.w(tag, "terabox api POST $pathname HTTP ${resp.code}: ${body.take(120)}")
                        return@withContext null
                    }
                    runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                }
            } catch (e: Exception) {
                if (stalled.get()) throw stallException()
                Log.w(tag, "terabox api POST $pathname failed: ${e.message}")
                null
            }
        }
    }

    private fun apiUrl(
        pathname: String,
        jsToken: String?,
        params: Map<String, String>,
        base: String = TB_API_BASE,
    ): String {
        // Write ops need the page-context bdstoken + dp-logid alongside the
        // jsToken (1.0.38): /api/list works with jsToken alone, precreate
        // and create reject calls without bdstoken (errno 4000023).
        val bdstoken = client.currentBdstoken()
        val dpLogid = client.currentDpLogid()
        val pairs = listOf(
            "app_id" to "250528",
            "web" to "1",
            "channel" to "dubox",
            "clienttype" to "0",
        ) + (if (!jsToken.isNullOrEmpty()) listOf("jsToken" to jsToken) else emptyList()) +
            (if (bdstoken.isNotEmpty()) listOf("bdstoken" to bdstoken) else emptyList()) +
            (if (dpLogid.isNotEmpty()) listOf("dp-logid" to dpLogid) else emptyList()) +
            params.entries.map { it.key to it.value }
        return "$base$pathname?" + queryString(*pairs.toTypedArray())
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

/** stall decision (1.0.95): no progress movement for the full window */
fun teraBoxStalled(lastProgressMs: Long, nowMs: Long): Boolean =
    lastProgressMs > 0L && nowMs - lastProgressMs >= TB_STALL_TIMEOUT_MS

/**
 * Destination filename for the TeraBox write path — port of the
 * extension's `sanitizeTeraBoxFileName`
 * (`nextgen-extension/src/utils/uploaders.js`). TeraBox rejects
 * emoji, fullwidth punctuation (｜：（）“”), and overly long names
 * with errno -7 at precreate. Android used to replace every
 * non-ASCII char with "_" but never capped length, so Facebook
 * shares — yt-dlp names like "33K views · 905 reactions ｜ Would
 * you… 🌅🚗 … [1715293040043275].mkv" (136 chars) — all died at
 * precreate while short Instagram names ("Video by x [id].mp4")
 * uploaded fine (1.0.96, user bug: 6 FB rows failed, IG rows OK).
 * Only the remote write name is sanitized; the gallery title and
 * local file name stay untouched, and the extension is kept as-is
 * (.mkv stays .mkv — never lie about the container).
 */
fun sanitizeTeraBoxFileName(filename: String): String {
    // NB: no substringBefore('?') like the extension — Android passes a
    // real filename, and FB titles contain "?" ("…looked like this?
    // 🌅🚗 … .mkv"); cutting there would lose the extension. The
    // forbidden-char pass below turns "?" into "_" instead.
    var name = filename.substringAfterLast('/')
    // drop emoji + variation selectors (extension ranges)
    name = buildString {
        var i = 0
        while (i < name.length) {
            val cp = Character.codePointAt(name, i)
            if (cp !in 0x1F000..0x1FAFF && cp !in 0x2600..0x27BF && cp != 0xFE0F) {
                appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
    }
    // map fullwidth → halfwidth where safe, else underscore
    name = name
        .replace('／', '/')
        .replace('：', ':')
        .replace("（", "").replace("）", "")
        .replace('｜', '|')
        .replace('“', '"').replace('”', '"')
        .replace(Regex("[，、；]"), "_")
    // strip chars TeraBox forbids outright + control chars
    name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    name = name.filter { it.code !in 0x00..0x1F && it.code != 0x7F }
    // collapse whitespace/underscore runs, trim dots+spaces at the ends
    name = name.replace(Regex("\\s+"), " ").trim()
        .replace(Regex("[._\\s]+$"), "")
    name = name.replace(Regex("_+"), "_")
    // cap length at 120 (extension-proven), keeping the extension;
    // never split a surrogate pair at the cut
    val maxLen = 120
    if (name.length > maxLen) {
        val ext = Regex("(\\.[A-Za-z0-9]{1,8})$").find(name)?.value.orEmpty()
        val base = if (ext.isNotEmpty()) name.dropLast(ext.length) else name
        var cut = base.take(maxLen - ext.length).replace(Regex("[._\\s]+$"), "")
        if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        name = cut + ext
    }
    if (name.isBlank() || name == "." || name == "..") return "upload"
    // a name that was only emoji + extension (".mkv") keeps its type
    if (name.startsWith(".")) return "upload$name"
    return name
}

/**
 * Final write-op failure wording (1.0.95): 4000023 surviving the
 * refresh + www legs is the extension's security-verification wall
 * (CAPTCHA), -6 is a dead login — name the exact fix instead of a
 * bare errno the row truncates.
 */
fun teraBoxWriteError(op: String, errno: Int, errmsg: String): String = when (errno) {
    4000023 ->
        "TeraBox $op rejected: security verification required (errno 4000023: need verify) — " +
            "open terabox.com, complete any CAPTCHA/security prompt, then tap Retry."
    -6 ->
        "TeraBox $op failed: not logged in (errno -6) — re-sync the TeraBox cookie " +
            "from the extension or log in again in Settings, then tap Retry."
    -7 ->
        "TeraBox $op failed: file name rejected (errno -7): $errmsg"
    else -> "TeraBox $op failed (errno $errno): $errmsg"
}

/** counts bytes as OkHttp drains them, for real intra-chunk progress */
private class CountingRequestBody(
    private val delegate: RequestBody,
    private val onWritten: (Long) -> Unit,
) : RequestBody() {
    override fun contentType() = delegate.contentType()
    override fun contentLength(): Long =
        runCatching { delegate.contentLength() }.getOrDefault(-1L)

    override fun writeTo(sink: BufferedSink) {
        var written = 0L
        val counting = object : ForwardingSink(sink) {
            override fun write(source: Buffer, byteCount: Long) {
                super.write(source, byteCount)
                written += byteCount
                onWritten(written)
            }
        }
        val buffered = counting.buffer()
        delegate.writeTo(buffered)
        buffered.flush()
    }
}
