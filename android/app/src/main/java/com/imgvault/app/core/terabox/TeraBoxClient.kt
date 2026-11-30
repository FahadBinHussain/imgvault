package com.imgvault.app.core.terabox

import android.util.Log
import com.imgvault.app.core.settings.SettingsRepository
import java.io.File
import java.io.FileInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.serialization.encodeToString
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * A TeraBox API client that runs entirely in the app — no extension, no
 * browser tab, no hidden scrape.
 *
 * The jsToken comes from the in-app TeraBox WebView login (1.0.15): a real
 * browser's page has `window.jsToken`, and the WebView keeps the session
 * cookie fresh itself. A plain GET of https://www.terabox.com/ from this
 * phone's network returns only the 8 KB logged-out landing page with no
 * token in it (the VM's datacenter IP gets the full page; the phone's
 * carrier IP does not), so the plain-HTTP scrape is only a fallback — the
 * stored WebView token is tried first. That token + the user's TeraBox
 * session cookie (kept fresh by the WebView, or pasted in Settings) is
 * everything the /api/list and /api/filemetas calls need.
 *
 * Stored TeraBox dlinks (thumbnail + video) expire in 8h, so a gallery
 * video older than a day has BOTH links dead. This client mints fresh ones:
 * /api/list carries `thumbs.{icon,url1,url2,url3}` per file (url3 is the
 * largest, ~850px) and /api/filemetas with dlink=1 returns a fresh download
 * link. The root listing is cached 60s so a gallery full of TeraBox videos
 * shares one listing instead of one per tile.
 *
 * Fails loudly by returning null and logging the errno — a missing cookie,
 * a captcha gate, or a dead session must surface as "TeraBox needs attention"
 * in the UI, never as a silent placeholder.
 */
class TeraBoxClient(
    private val settings: SettingsRepository,
    private val http: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private var cachedJsToken: String? = null
    private var jsTokenAtMs: Long = 0

    private var cachedListing: List<TeraBoxFile>? = null
    private var listingAtMs: Long = 0

    private val tag = "ImgVault"

    data class TeraBoxFile(
        val fsId: String,
        val path: String,
        val name: String,
        val thumbUrl3: String,
        val thumbUrl2: String,
        val thumbUrl1: String,
        val thumbIcon: String,
    ) {
        /** the largest usable thumbnail, or empty */
        val bestThumb: String
            get() = thumbUrl3.ifEmpty { thumbUrl2 }.ifEmpty { thumbUrl1 }.ifEmpty { thumbIcon }
    }

    /**
     * The session cookie from Settings, cleaned before it is sent. The
     * raw string Edge gives back has duplicate names (two g_state, two
     * csrfToken, two ndut_fmt) and the g_state values are JSON with \"
     * escapes — a raw header with those confuses TeraBox's cookie parser.
     * Drop g_state entirely and keep only the last value per name.
     */
    private fun cookie(): String? {
        val raw = settings.teraboxCookie?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val byName = linkedMapOf<String, String>()
        raw.split(";").forEach { part ->
            val p = part.trim()
            val eq = p.indexOf("=")
            if (eq > 0) {
                val name = p.substring(0, eq).trim()
                if (name.isNotEmpty() && name != "g_state") {
                    byName[name] = p.substring(eq + 1).trim()
                }
            }
        }
        if (byName.isEmpty()) return null
        return byName.entries.joinToString("; ") { (n, v) -> "$n=$v" }
    }

    fun hasCookie(): Boolean = !cookie().isNullOrBlank()

    /**
     * The jsToken. First the one the TeraBox WebView login captured and
     * stored (1.0.15) — a real browser's page has the token, while a plain
     * HTTP GET from this phone's network returns the 8 KB logged-out landing
     * page with no token in it. Only when there is no stored token (or it is
     * older than ~12h) does the client fall back to the plain-HTTP scrape,
     * which works from some networks. Cached ~12h like the extension; a
     * fetch that finds nothing is retried on the next call (no negative
     * cache — a captcha clears on its own).
     *
     * The HTTP call is blocking, so it runs on Dispatchers.IO — the gallery
     * tile calls this from the main thread and a network call there throws
     * NetworkOnMainThreadException (whose message is null, which is why the
     * first build logged only "fetch failed: null").
     */
    private suspend fun jsToken(forceFresh: Boolean = false): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        // The session refresher (headless WebView) can save a NEW token
        // while this client still holds an OLD one in memory. The stored
        // token's timestamp is the authority: when it is newer than the
        // cached one, the cached one is stale and must not be returned.
        val storedFirst = settings.teraboxJsToken?.trim().orEmpty()
        val storedFirstAt = settings.teraboxJsTokenAtMs
        if (!forceFresh && storedFirst.length >= 10 && storedFirstAt > 0 &&
            storedFirstAt > jsTokenAtMs && now - storedFirstAt < JS_TOKEN_TTL_MS
        ) {
            cachedJsToken = storedFirst
            jsTokenAtMs = storedFirstAt
            return@withContext storedFirst
        }
        if (!forceFresh && cachedJsToken != null && now - jsTokenAtMs < JS_TOKEN_TTL_MS) {
            return@withContext cachedJsToken
        }
        // the WebView-captured token first, when fresh — it avoids a
        // homepage fetch. The plain-HTTP scrape below is the fallback and
        // works from the phone too, as long as the stored cookie rides
        // along (see the Cookie header in the fetch).
        if (!forceFresh) {
            val stored = settings.teraboxJsToken?.trim().orEmpty()
            val storedAt = settings.teraboxJsTokenAtMs
            if (stored.length >= 10 && storedAt > 0 && now - storedAt < JS_TOKEN_TTL_MS) {
                cachedJsToken = stored
                jsTokenAtMs = storedAt
                return@withContext stored
            }
        }
        val html = try {
            // Send the stored session cookie with this fetch. Without it
            // TeraBox answers the phone's carrier IP with the 8 KB
            // logged-out landing page (no jsToken in it); with it the
            // same phone gets the full logged-in page and the token.
            // Verified live 2026-11-28: phone curl + cookie = 23,452-byte
            // page with fn("<jsToken>"); without = 8,051-byte page, none.
            val cookie = cookie()
            val reqBuilder = Request.Builder()
                .url("$TOKEN_BASE/")
                .header("User-Agent", USER_AGENT)
            if (!cookie.isNullOrBlank()) reqBuilder.header("Cookie", cookie)
            val req = reqBuilder.build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(tag, "terabox homepage HTTP ${resp.code} — no jsToken")
                    return@withContext null
                }
                resp.body?.string().orEmpty()
            }
        } catch (e: Exception) {
            Log.w(tag, "terabox homepage fetch failed: ${e.message}")
            return@withContext null
        }
        // the page embeds fn("<64-hex-token>") — the same pattern the
        // extension's hidden-tab scrape reads out of window.jsToken.
        val token = JS_TOKEN_RE.find(html)?.groupValues?.getOrNull(1).orEmpty()
        if (token.isEmpty()) {
            Log.w(tag, "terabox homepage had no jsToken (captcha gate?)")
            return@withContext null
        }
        cachedJsToken = token
        jsTokenAtMs = now
        return@withContext token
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

    private suspend fun apiGet(url: String, cookie: String): JsonObject? = withContext(Dispatchers.IO) {
        return@withContext try {
            val req = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "$API_BASE/")
                .header("User-Agent", USER_AGENT)
                .header("X-Requested-With", "XMLHttpRequest")
                .build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(tag, "terabox api HTTP ${resp.code}: ${body.take(120)}")
                    return@withContext null
                }
                runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            }
        } catch (e: Exception) {
            Log.w(tag, "terabox api call failed: ${e.message}")
            null
        }
    }

    /**
     * List the root folder (paginated past the 100-per-page cap). Cached 60s.
     * Returns an empty list on failure — the caller logs the errno.
     */
    private suspend fun listRoot(forceFresh: Boolean = false): List<TeraBoxFile> {
        val cookie = cookie() ?: return emptyList()
        val now = System.currentTimeMillis()
        if (!forceFresh && cachedListing != null && now - listingAtMs < LISTING_TTL_MS) {
            return cachedListing.orEmpty()
        }
        val token = jsToken(forceFresh) ?: return emptyList()
        val all = mutableListOf<TeraBoxFile>()
        var page = 1
        while (page <= MAX_PAGES) {
            val url = apiUrl("/api/list", token, mapOf(
                "dir" to "/",
                "order" to "time",
                "desc" to "1",
                "showempty" to "0",
                "web_tt" to "1",
                "num" to PAGE_SIZE.toString(),
                "page" to page.toString(),
            ))
            val obj = apiGet(url, cookie)
            if (obj == null) {
                Log.w(tag, "terabox /api/list page $page: no response")
                return emptyList()
            }
            val errno = obj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
            if (errno == ERRNO_NEED_VERIFY && !forceFresh) {
                // stale token — one forced refresh, then retry this page once.
                val fresh = jsToken(forceFresh = true) ?: return emptyList()
                val retryUrl = apiUrl("/api/list", fresh, mapOf(
                    "dir" to "/",
                    "order" to "time",
                    "desc" to "1",
                    "showempty" to "0",
                    "web_tt" to "1",
                    "num" to PAGE_SIZE.toString(),
                    "page" to page.toString(),
                ))
                val retryObj = apiGet(retryUrl, cookie) ?: return emptyList()
                val retryErrno = retryObj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
                if (retryErrno != 0) {
                    Log.w(tag, "terabox /api/list page $page after token refresh: errno=$retryErrno")
                    return emptyList()
                }
                val list = retryObj["list"]?.jsonArray.orEmpty()
                list.forEach { el -> parseFile(el.jsonObject)?.let { all.add(it) } }
                if (list.size < PAGE_SIZE) break
                page += 1
                continue
            }
            if (errno != 0) {
                Log.w(tag, "terabox /api/list page $page: errno=$errno")
                return emptyList()
            }
            val list = obj["list"]?.jsonArray.orEmpty()
            list.forEach { el -> parseFile(el.jsonObject)?.let { all.add(it) } }
            if (list.size < PAGE_SIZE) break
            page += 1
        }
        cachedListing = all
        listingAtMs = now
        return all
    }

    private fun parseFile(obj: JsonObject): TeraBoxFile? {
        if (obj["isdir"]?.jsonPrimitive?.content?.toIntOrNull() == 1) return null
        val thumbs = obj["thumbs"]?.jsonObject
        return TeraBoxFile(
            fsId = obj["fs_id"]?.jsonPrimitive?.content.orEmpty(),
            path = obj["path"]?.jsonPrimitive?.content.orEmpty(),
            name = obj["server_filename"]?.jsonPrimitive?.content.orEmpty(),
            thumbUrl3 = thumbs?.get("url3")?.jsonPrimitive?.content.orEmpty(),
            thumbUrl2 = thumbs?.get("url2")?.jsonPrimitive?.content.orEmpty(),
            thumbUrl1 = thumbs?.get("url1")?.jsonPrimitive?.content.orEmpty(),
            thumbIcon = thumbs?.get("icon")?.jsonPrimitive?.content.orEmpty(),
        )
    }

    private suspend fun filePath(fsId: String, fileName: String): String? {
        if (fsId.isEmpty() && fileName.isEmpty()) return null
        val entries = listRoot()
        val hit = when {
            fsId.isNotEmpty() -> entries.firstOrNull { it.fsId == fsId }
            else -> null
        } ?: entries.firstOrNull { it.name.isNotEmpty() && it.name == fileName }
        return hit?.path?.ifEmpty { null }
    }

    /**
     * A fresh thumbnail URL for a TeraBox file id, or null when the file is
     * not on the account, the cookie is missing, or the API refused.
     */
    suspend fun resolveThumbnail(fsId: String): String? {
        val target = fsId.trim()
        if (target.isEmpty()) return null
        if (cookie() == null) {
            Log.w(tag, "terabox thumbnail: no cookie set — paste the TeraBox cookie in Settings")
            return null
        }
        val entries = listRoot()
        val hit = entries.firstOrNull { it.fsId == target }
        if (hit == null) {
            Log.w(tag, "terabox thumbnail: fs_id $target not in root listing")
            return null
        }
        return hit.bestThumb.ifEmpty { null }
    }

    /**
     * A fresh, currently-valid download link (dlink) for a TeraBox file, or
     * null when unavailable. Stored dlinks carry an 8h expiry — this is the
     * refresh the video player and the frame decoder need.
     */
    suspend fun resolveDlink(fsId: String, fileName: String = ""): String? {
        if (cookie() == null) {
            Log.w(tag, "terabox dlink: no cookie set — paste the TeraBox cookie in Settings")
            return null
        }
        val path = filePath(fsId, fileName) ?: run {
            Log.w(tag, "terabox dlink: no path for fs_id=$fsId name=$fileName")
            return null
        }
        val cookie = cookie() ?: return null
        val token = jsToken() ?: return null
        val url = apiUrl("/api/filemetas", token, mapOf(
            "target" to "[\"$path\"]",
            "dlink" to "1",
            "origin" to "dlna",
        ))
        val obj = apiGet(url, cookie) ?: return null
        val errno = obj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
        if (errno != 0) {
            Log.w(tag, "terabox /api/filemetas errno=$errno for $path")
            return null
        }
        val info = obj["info"]?.jsonArray?.firstOrNull()?.jsonObject
        return info?.get("dlink")?.jsonPrimitive?.content?.ifEmpty { null }
    }

    /**
     * The result of a finished TeraBox upload: everything the gallery row
     * needs (the file's path + id on the account, a fresh dlink, a thumb).
     */
    data class TeraBoxUploadResult(
        val path: String,
        val fsId: String,
        val dlink: String,
        val thumbUrl: String,
        val sizeBytes: Long,
    )

    /**
     * Upload a local file to the TeraBox account root — the PCS chunked
     * protocol, ported from the extension's TeraBoxUploader
     * (`nextgen-extension/src/utils/uploaders.js`):
     *
     *   precreate (block list of "absent" md5s) -> locateupload (the chunk
     *   host) -> superfile2 (one 4 MB chunk at a time, each returns its
     *   md5) -> create (finalise with the real md5 list) -> filemetas
     *   (fresh dlink + thumbs).
     *
     * No resume in V1: a failed upload is retried whole by WorkManager and
     * the queue keeps the file, so nothing is lost. A file that already
     * exists server-side (`return_type == 2` on precreate) is a rapid
     * upload — no bytes are sent at all. Throws ImgVaultException with the
     * errno on any step, so the worker can fail loudly naming the step.
     */
    suspend fun uploadFile(
        localFile: File,
        remoteName: String,
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): TeraBoxUploadResult = withContext(Dispatchers.IO) {
        val cookie = cookie()
            ?: throw com.imgvault.app.data.ImgVaultException(
                "TeraBox has no session cookie — log in to TeraBox in Settings first.",
            )
        val token = jsToken()
            ?: throw com.imgvault.app.data.ImgVaultException(
                "TeraBox has no jsToken — open the gallery once so the session refreshes, then retry.",
            )
        val size = localFile.length()
        val safeName = remoteName.replace(Regex("[^A-Za-z0-9._\- ]"), "_").ifBlank { "upload" }
        val path = "/$safeName"
        val chunkSize = UPLOAD_CHUNK_SIZE
        val chunkCount = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
        val dummyBlocks = List(chunkCount) { ABSENT_BLOCK_MD5 }

        // precreate
        val pre = apiPost(
            "/api/precreate",
            token,
            mapOf(
                "path" to path,
                "autoinit" to "1",
                "target_path" to "/",
                "block_list" to json.encodeToString(dummyBlocks),
                "local_mtime" to (System.currentTimeMillis() / 1000).toString(),
                "file_limit_switch_v34" to "true",
            ),
            cookie,
        ) ?: throw com.imgvault.app.data.ImgVaultException("TeraBox precreate got no answer.")
        val preErrno = pre["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
        if (preErrno != 0) {
            throw com.imgvault.app.data.ImgVaultException(
                "TeraBox precreate failed (errno $preErrno): " +
                    (pre["errmsg"]?.jsonPrimitive?.content.orEmpty()),
            )
        }
        if (pre["return_type"]?.jsonPrimitive?.content?.toIntOrNull() == 2) {
            // rapid upload: the server already holds these exact bytes
            return@withContext finishUpload(path, size)
        }
        val uploadId = pre["uploadid"]?.jsonPrimitive?.content.orEmpty()
        if (uploadId.isEmpty()) {
            throw com.imgvault.app.data.ImgVaultException("TeraBox precreate returned no uploadid.")
        }

        // locate the chunk host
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
            throw com.imgvault.app.data.ImgVaultException("TeraBox upload left a chunk unconfirmed.")
        }

        // create (finalise)
        val created = apiPost(
            "/api/create",
            token,
            mapOf(
                "path" to path,
                "size" to size.toString(),
                "uploadid" to uploadId,
                "target_path" to "/",
                "block_list" to json.encodeToString(complete),
                "local_mtime" to (System.currentTimeMillis() / 1000).toString(),
            ),
            cookie,
            extraParams = mapOf("isdir" to "0", "rtype" to "1"),
        ) ?: throw com.imgvault.app.data.ImgVaultException("TeraBox create got no answer.")
        val createErrno = created["errno"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
        if (createErrno != 0) {
            throw com.imgvault.app.data.ImgVaultException(
                "TeraBox create failed (errno $createErrno): " +
                    (created["errmsg"]?.jsonPrimitive?.content.orEmpty()),
            )
        }
        val createdPath = created["path"]?.jsonPrimitive?.content?.ifBlank { path } ?: path
        finishUpload(createdPath, size)
    }

    /** dlink + thumb for a file that now exists on the account */
    private suspend fun finishUpload(path: String, size: Long): TeraBoxUploadResult {
        val fsId = filePathToFsId(path)
        val dlink = resolveDlink(fsId, "")
        val thumb = if (fsId.isNotEmpty()) resolveThumbnail(fsId).orEmpty() else ""
        return TeraBoxUploadResult(path = path, fsId = fsId, dlink = dlink.orEmpty(), thumbUrl = thumb, sizeBytes = size)
    }

    /** the fs_id of a file by its remote path (fresh listing, not the cache) */
    private suspend fun filePathToFsId(path: String): String {
        val files = listRoot(forceFresh = true)
        return files.firstOrNull { it.path == path }?.fsId.orEmpty()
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
        throw com.imgvault.app.data.ImgVaultException("TeraBox locateupload returned no upload host.")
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
        val qp = StringBuilder()
        fun add(key: String, value: String) {
            if (qp.isNotEmpty()) qp.append('&')
            qp.append(URLEncoder.encode(key, "UTF-8"))
            qp.append('=')
            qp.append(URLEncoder.encode(value, "UTF-8"))
        }
        add("method", "upload")
        add("path", path)
        add("uploadid", uploadId)
        add("partseq", partSeq.toString())
        add("app_id", "250528")
        add("web", "1")
        add("channel", "dubox")
        add("clienttype", "0")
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
                lastError = com.imgvault.app.data.ImgVaultException(
                    "TeraBox chunk $partSeq upload failed: ${respBody.take(200)}",
                )
            } catch (e: Exception) {
                lastError = e
            }
            if (attempt < 2) kotlinx.coroutines.delay(1000L * (attempt + 1))
        }
        throw lastError ?: com.imgvault.app.data.ImgVaultException("TeraBox chunk $partSeq upload failed.")
    }

    /** POST a form to a /api/* endpoint (jsToken in the query, cookie in the header) */
    private suspend fun apiPost(
        pathname: String,
        token: String?,
        fields: Map<String, String>,
        cookie: String,
        extraParams: Map<String, String> = emptyMap(),
    ): JsonObject? = withContext(Dispatchers.IO) {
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

    companion object {
        private const val API_BASE = "https://dm.terabox.com"
        private const val TOKEN_BASE = "https://www.terabox.com"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private const val JS_TOKEN_TTL_MS = 12L * 60 * 60 * 1000
        private const val LISTING_TTL_MS = 60L * 1000
        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 100
        private const val ERRNO_NEED_VERIFY = 4000023

        /** 4 MB chunks — the extension's TeraBoxUploader chunk size */
        private const val UPLOAD_CHUNK_SIZE = 4 * 1024 * 1024

        /** the md5 the PCS API uses as the "this block is absent" sentinel */
        private const val ABSENT_BLOCK_MD5 = "5910a591dd8fc18c32a8f3df4fdc1761"

        /** fn("<token>") in the homepage HTML — the jsToken the extension scrapes from a tab */
        private val JS_TOKEN_RE = Regex("""fn\("([A-Za-z0-9]{10,})"\)""")

        /**
         * TeraBox dlinks embed the file id: ?fid=<vuk>-<app>-<fs_id> — the
         * trailing numeric segment IS the fs_id (verified against the DB).
         */
        fun fsIdFromUrl(url: String): String {
            return try {
                val fid = url.substringAfter("fid=", "").substringBefore("&").substringBefore("#")
                if (fid.isEmpty()) return ""
                val decoded = URLDecoder.decode(fid, "UTF-8")
                val last = decoded.split("-").lastOrNull().orEmpty()
                if (last.isNotEmpty() && last.all { it.isDigit() }) last else ""
            } catch (_: Exception) {
                ""
            }
        }
    }
}
