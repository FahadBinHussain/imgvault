package com.imgvault.app.core.terabox

import android.util.Log
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.trash.TeraBoxDeleteOutcome
import com.imgvault.app.data.trash.TrashLogic
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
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
        /** Resolve listing fields (parity #15); defaults keep old call sites */
        val sizeBytes: Long? = null,
        val folder: String = "root",
        val isDirectory: Boolean = false,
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

    /** the sanitized session cookie, for the uploader (null when not logged in) */
    fun sessionCookie(): String? = cookie()

    /** the current jsToken, for the uploader (null when no token is held) */
    suspend fun currentJsToken(): String? = jsToken()

    /** a freshly scraped jsToken, ignoring every cache (1.0.94 write-retry) */
    suspend fun forceFreshJsToken(): String? = jsToken(forceFresh = true)

    /** the bdstoken for write ops, for the uploader (empty when never scraped) */
    fun currentBdstoken(): String = settings.teraboxBdstoken?.trim().orEmpty()

    /** the dp-logid for write ops, for the uploader (empty when never scraped) */
    fun currentDpLogid(): String = settings.teraboxDpLogid?.trim().orEmpty()

    /** a fresh root listing, for the uploader (finds a file it just created) */
    suspend fun listRootFiles(): List<TeraBoxFile> = listRoot(forceFresh = true)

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
        } catch (e: CancellationException) {
            throw e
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

    /** an API GET either answered JSON or failed with the real reason */
    private sealed interface ApiResult {
        data class Json(val obj: JsonObject) : ApiResult
        data class Failed(val failure: TeraBoxMintOutcome.Failed) : ApiResult
    }

    private suspend fun apiGetDetailed(url: String, cookie: String): ApiResult =
        withContext(Dispatchers.IO) {
            try {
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
                        return@withContext ApiResult.Failed(
                            TeraBoxMintOutcome.Failed(
                                "TeraBox answered HTTP ${resp.code} — tap Retry",
                            ),
                        )
                    }
                    val obj = runCatching {
                        json.parseToJsonElement(body).jsonObject
                    }.getOrNull()
                    if (obj == null) {
                        Log.w(tag, "terabox api answered non-JSON: ${body.take(120)}")
                        return@withContext ApiResult.Failed(
                            TeraBoxMintOutcome.Failed(
                                "TeraBox answered something unreadable — tap Retry",
                            ),
                        )
                    }
                    ApiResult.Json(obj)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "terabox api call failed: ${e.message}")
                ApiResult.Failed(
                    TeraBoxMintOutcome.Failed(
                        "TeraBox unreachable (${e.message ?: "network error"}) — tap Retry",
                    ),
                )
            }
        }

    private suspend fun apiGet(url: String, cookie: String): JsonObject? =
        (apiGetDetailed(url, cookie) as? ApiResult.Json)?.obj

    /** a root listing either succeeded or failed with the real reason */
    private sealed interface ListingResult {
        data class Ok(val files: List<TeraBoxFile>) : ListingResult
        data class Failed(val failure: TeraBoxMintOutcome.Failed) : ListingResult
    }

    /**
     * List the root folder (paginated past the 100-per-page cap), cached
     * 60s, with the failure REASON attached. The old shape returned an
     * empty list for every failure, so "session dead", "security
     * verification required" and "file gone" were indistinguishable —
     * the tile could only say "TeraBox refresh failed".
     *
     * errno 4000023 is NOT retried here with a forced plain-HTTP token
     * scrape (that scrape is dead — simple-verify gate). It surfaces as
     * needsVerify so the caller runs the headless-WebView page-context
     * refresh (TeraBoxSessionRefresher) and retries the mint once.
     */
    private suspend fun listRootDetailed(forceFresh: Boolean = false): ListingResult {
        fun fail(failure: TeraBoxMintOutcome.Failed): ListingResult {
            Log.w(tag, "terabox /api/list: ${failure.message}")
            return ListingResult.Failed(failure)
        }
        val cookie = cookie() ?: return fail(teraBoxNoCookieFailure())
        val now = System.currentTimeMillis()
        if (!forceFresh && cachedListing != null && now - listingAtMs < LISTING_TTL_MS) {
            return ListingResult.Ok(cachedListing.orEmpty())
        }
        val token = jsToken(forceFresh) ?: return fail(teraBoxNoTokenFailure())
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
            val obj = when (val result = apiGetDetailed(url, cookie)) {
                is ApiResult.Json -> result.obj
                is ApiResult.Failed -> return fail(result.failure)
            }
            val errno = obj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
            if (errno != 0) {
                return fail(
                    teraBoxErrnoFailure(
                        errno,
                        obj["errmsg"]?.jsonPrimitive?.content,
                    ),
                )
            }
            val list = obj["list"]?.jsonArray.orEmpty()
            list.forEach { el -> parseFile(el.jsonObject)?.let { all.add(it) } }
            if (list.size < PAGE_SIZE) break
            page += 1
        }
        cachedListing = all
        listingAtMs = now
        return ListingResult.Ok(all)
    }

    /**
     * List the root folder (paginated past the 100-per-page cap). Cached 60s.
     * Returns an empty list on failure — the caller logs the errno.
     *
     * Strict mode is for deletes: a listing failure THROWS instead of
     * returning an empty list, so a delete never reads "file already gone"
     * out of a broken listing and orphans the blob (same rule as the
     * extension's `resolveTeraBoxFilePath` fallback).
     */
    private suspend fun listRoot(forceFresh: Boolean = false, strict: Boolean = false): List<TeraBoxFile> {
        return when (val result = listRootDetailed(forceFresh)) {
            is ListingResult.Ok -> result.files
            is ListingResult.Failed -> {
                if (strict) throw ImgVaultException(result.failure.message)
                emptyList()
            }
        }
    }

    private fun parseFile(obj: JsonObject): TeraBoxFile? {
        val entry = parseEntry(obj, "root")
        return if (entry.isDirectory) null else entry
    }

    /** one `/api/list` entry, folder-tagged — directories included */
    internal fun parseEntry(obj: JsonObject, folder: String): TeraBoxFile {
        val thumbs = obj["thumbs"]?.jsonObject
        return TeraBoxFile(
            fsId = obj["fs_id"]?.jsonPrimitive?.content.orEmpty(),
            path = obj["path"]?.jsonPrimitive?.content.orEmpty(),
            name = obj["server_filename"]?.jsonPrimitive?.content.orEmpty(),
            thumbUrl3 = thumbs?.get("url3")?.jsonPrimitive?.content.orEmpty(),
            thumbUrl2 = thumbs?.get("url2")?.jsonPrimitive?.content.orEmpty(),
            thumbUrl1 = thumbs?.get("url1")?.jsonPrimitive?.content.orEmpty(),
            thumbIcon = thumbs?.get("icon")?.jsonPrimitive?.content.orEmpty(),
            sizeBytes = obj["size"]?.jsonPrimitive?.content?.toLongOrNull(),
            folder = folder,
            isDirectory = obj["isdir"]?.jsonPrimitive?.content?.toIntOrNull() == 1,
        )
    }

    /**
     * Every file on the account, recursively (parity #15 Resolve) —
     * the extension's `listAllTeraBoxFiles`: `/api/list` per folder,
     * paginated past the 100-per-page cap, BFS over subfolders,
     * each file tagged with its folder (`root` for `/`). Any errno,
     * non-list answer or page-cap hit THROWS with the reason — a
     * partial listing would flip healthy files to broken. Orphan
     * judgement stays root-only in the classifier; non-root files
     * are listed so their references still count as found.
     */
    suspend fun listAllFilesStrict(
        onProgress: (String) -> Unit = {},
    ): List<TeraBoxFile> {
        val cookie = cookie()
            ?: throw ImgVaultException(teraBoxNoCookieFailure().message)
        val token = jsToken(forceFresh = false)
            ?: throw ImgVaultException(teraBoxNoTokenFailure().message)
        val all = mutableListOf<TeraBoxFile>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue.addLast("/" to "root")
        val visited = linkedSetOf<String>()
        while (queue.isNotEmpty()) {
            if (visited.size > MAX_LISTING_FOLDERS) {
                throw ImgVaultException(
                    "TeraBox listing exceeded $MAX_LISTING_FOLDERS folders — " +
                        "refusing to report integrity from a truncated listing.",
                )
            }
            val (dir, folder) = queue.removeFirst()
            if (!visited.add(dir)) continue
            var page = 1
            while (true) {
                if (page > MAX_PAGES) {
                    throw ImgVaultException(
                        "TeraBox /api/list exceeded $MAX_PAGES pages for $dir — " +
                            "aborting with no counts rather than a truncated listing.",
                    )
                }
                onProgress("Listing TeraBox $dir… ${all.size} files so far")
                val url = apiUrl("/api/list", token, mapOf(
                    "dir" to dir,
                    "order" to "time",
                    "desc" to "1",
                    "showempty" to "0",
                    "web_tt" to "1",
                    "num" to PAGE_SIZE.toString(),
                    "page" to page.toString(),
                ))
                val obj = when (val result = apiGetDetailed(url, cookie)) {
                    is ApiResult.Json -> result.obj
                    is ApiResult.Failed -> throw ImgVaultException(result.failure.message)
                }
                val errno = obj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
                val list = obj["list"]?.jsonArray
                if (errno != 0 || list == null) {
                    throw ImgVaultException(
                        teraBoxErrnoFailure(
                            errno,
                            obj["errmsg"]?.jsonPrimitive?.content,
                        ).message,
                    )
                }
                for (element in list) {
                    val entry = parseEntry(element.jsonObject, folder)
                    if (entry.isDirectory) {
                        val subDir = entry.path.ifEmpty {
                            (if (dir.endsWith("/")) dir else "$dir/") + entry.name
                        }
                        if (subDir.isNotEmpty() && subDir !in visited) {
                            queue.addLast(subDir to entry.name.ifEmpty { subDir })
                        }
                    } else {
                        all += entry
                    }
                }
                if (list.size < PAGE_SIZE) break
                page++
            }
        }
        return all
    }

    private suspend fun filePath(fsId: String, fileName: String): String? {
        if (fsId.isEmpty() && fileName.isEmpty()) return null
        val entries = listRoot()
        return findInRoot(entries, fsId, fileName)
    }

    /**
     * The path of a file by fs_id / name, or null when the listing
     * SUCCEEDED and the file is not on the account. A listing failure
     * THROWS — a delete must never read "file already gone" out of a broken
     * listing and orphan the blob.
     */
    suspend fun filePathStrict(fsId: String, fileName: String): String? {
        if (fsId.isEmpty() && fileName.isEmpty()) return null
        val entries = listRoot(forceFresh = true, strict = true)
        return findInRoot(entries, fsId, fileName)
    }

    private fun findInRoot(entries: List<TeraBoxFile>, fsId: String, fileName: String): String? {
        val hit = when {
            fsId.isNotEmpty() -> entries.firstOrNull { it.fsId == fsId }
            else -> null
        } ?: entries.firstOrNull { it.name.isNotEmpty() && it.name == fileName }
        return hit?.path?.ifEmpty { null }
    }

    /**
     * Delete one file by path (`/api/filemanager?opera=delete`).
     *
     * ONE path per call, on purpose: a batch that contains a path that is
     * already gone fails the WHOLE batch (errno 12, every entry -9 —
     * measured live 2026-12-02), so a multi-path call can never tell which
     * paths it actually deleted. The caller deletes one path at a time and
     * maps the single errno through [TrashLogic.classifyTeraBoxDelete].
     *
     * The delete moves the file to the recycle bin (recoverable) — it never
     * clears the bin. Write ops need bdstoken + dp-logid from the page
     * context, like the uploader's precreate; without them the call fails
     * with errno -6 / 4000023.
     */
    suspend fun deleteFile(path: String): TeraBoxDeleteOutcome = withContext(Dispatchers.IO) {
        val cookie = cookie()
            ?: return@withContext TeraBoxDeleteOutcome.Failed(
                null,
                "No TeraBox cookie — paste the TeraBox cookie in Settings.",
            )
        val token = jsToken()
            ?: return@withContext TeraBoxDeleteOutcome.Failed(
                null,
                "No TeraBox jsToken — open the gallery once so the session refreshes, or paste a jsToken in Settings.",
            )
        val params = mutableMapOf("onnest" to "fail", "opera" to "delete")
        val bdstoken = currentBdstoken()
        if (bdstoken.isNotEmpty()) params["bdstoken"] = bdstoken
        val dpLogid = currentDpLogid()
        if (dpLogid.isNotEmpty()) params["dp-logid"] = dpLogid
        val url = apiUrl("/api/filemanager", token, params)
        val body = FormBody.Builder()
            .add("filelist", json.encodeToString(JsonArray.serializer(), JsonArray(listOf(JsonPrimitive(path)))))
            .build()
        val responseText: String? = try {
            val req = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "$API_BASE/")
                .header("User-Agent", USER_AGENT)
                .header("X-Requested-With", "XMLHttpRequest")
                .post(body)
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(tag, "terabox filemanager delete HTTP ${resp.code}")
                    return@withContext TeraBoxDeleteOutcome.Failed(
                        null,
                        "TeraBox filemanager delete HTTP ${resp.code}",
                    )
                }
                text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "terabox filemanager delete failed: ${e.message}")
            return@withContext TeraBoxDeleteOutcome.Failed(
                null,
                "TeraBox delete call failed: ${e.message}",
            )
        }
        val obj = runCatching { json.parseToJsonElement(responseText.orEmpty()).jsonObject }.getOrNull()
            ?: return@withContext TeraBoxDeleteOutcome.Failed(
                null,
                "TeraBox delete answered with something that is not JSON.",
            )
        val errno = obj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
        val outcome = TrashLogic.classifyTeraBoxDelete(errno)
        if (outcome is TeraBoxDeleteOutcome.Failed) {
            Log.w(tag, "terabox delete $path: ${outcome.detail}")
        } else {
            Log.i(tag, "terabox delete $path: $outcome")
        }
        outcome
    }

    /** one /api/filemetas answer: the info object, or the real failure */
    private sealed interface MetasResult {
        data class Ok(val info: JsonObject?) : MetasResult
        data class Failed(val failure: TeraBoxMintOutcome.Failed) : MetasResult
    }

    /**
     * /api/filemetas for a KNOWN path — the exact call the working
     * upload path makes in finishUpload/fileLinks right after create.
     * No root-listing lookup, no fs_id match: the path alone mints a
     * fresh dlink + thumbnail. The tile heal used to ignore the
     * item's stored teraboxPath and depend on the root listing
     * containing the fs_id, so a listing failure (stale jsToken ->
     * errno 4000023), a moved file, or a wrong stored fs_id broke the
     * tile while uploads — path-based, page context refreshed first —
     * kept working (1.0.63).
     */
    private suspend fun fileMetasDetailed(path: String): MetasResult {
        val cookie = cookie() ?: return MetasResult.Failed(teraBoxNoCookieFailure())
        val token = jsToken() ?: return MetasResult.Failed(teraBoxNoTokenFailure())
        val url = apiUrl("/api/filemetas", token, mapOf(
            "target" to "[\"$path\"]",
            "dlink" to "1",
            "origin" to "dlna",
        ))
        val obj = when (val result = apiGetDetailed(url, cookie)) {
            is ApiResult.Json -> result.obj
            is ApiResult.Failed -> return MetasResult.Failed(result.failure)
        }
        val errno = obj["errno"]?.jsonPrimitive?.content?.toIntOrNull()
        if (errno != 0) {
            Log.w(tag, "terabox /api/filemetas errno=$errno for $path")
            return MetasResult.Failed(
                teraBoxErrnoFailure(errno, obj["errmsg"]?.jsonPrimitive?.content),
            )
        }
        return MetasResult.Ok(obj["info"]?.jsonArray?.firstOrNull()?.jsonObject)
    }

    private fun thumbFromInfo(info: JsonObject?): String {
        val thumbs = info?.get("thumbs")?.jsonObject
        return thumbs?.get("url3")?.jsonPrimitive?.content.orEmpty()
            .ifEmpty { thumbs?.get("url2")?.jsonPrimitive?.content.orEmpty() }
            .ifEmpty { thumbs?.get("url1")?.jsonPrimitive?.content.orEmpty() }
            .ifEmpty { thumbs?.get("icon")?.jsonPrimitive?.content.orEmpty() }
    }

    /**
     * Mint BOTH a fresh thumbnail and a fresh dlink for a known path
     * in one filemetas call, each with its real failure reason. This
     * is the tile heal's primary path when the item carries a stored
     * teraboxPath — the same shape the uploader proves works.
     */
    suspend fun mintByPathDetailed(path: String): List<TeraBoxMintOutcome> {
        val target = path.trim()
        if (target.isEmpty()) {
            return listOf(
                TeraBoxMintOutcome.Failed("No TeraBox path saved for this item"),
            )
        }
        return when (val metas = fileMetasDetailed(target)) {
            is MetasResult.Failed -> listOf(metas.failure)
            is MetasResult.Ok -> {
                val thumb = thumbFromInfo(metas.info)
                val dlink = metas.info?.get("dlink")
                    ?.jsonPrimitive?.content.orEmpty()
                listOf(
                    if (thumb.isNotEmpty()) {
                        TeraBoxMintOutcome.Success(thumb)
                    } else {
                        TeraBoxMintOutcome.Failed(
                            "TeraBox has no thumbnail for this file",
                        )
                    },
                    if (dlink.isNotEmpty()) {
                        TeraBoxMintOutcome.Success(dlink)
                    } else {
                        TeraBoxMintOutcome.Failed(
                            "TeraBox returned no download link for this file",
                        )
                    },
                )
            }
        }
    }

    /**
     * A fresh thumbnail URL, with the real failure reason attached
     * (see [TeraBoxMintOutcome]). A known [knownPath] mints by path
     * (the upload path's shape); the root-listing fs_id lookup is the
     * labelled second method when there is no path, or the path is
     * gone (renamed/moved on TeraBox — the fs_id is the stable id).
     */
    suspend fun resolveThumbnailDetailed(
        fsId: String,
        knownPath: String = "",
    ): TeraBoxMintOutcome {
        if (knownPath.isNotBlank()) {
            val byPath = mintByPathDetailed(knownPath).first()
            if (byPath is TeraBoxMintOutcome.Success) return byPath
            val failure = byPath as TeraBoxMintOutcome.Failed
            if (failure.errno != -9) return failure
            Log.w(
                tag,
                "terabox thumbnail: path $knownPath gone (errno -9) — " +
                    "second method: root-listing fs_id lookup",
            )
        }
        val target = fsId.trim()
        if (target.isEmpty()) {
            return TeraBoxMintOutcome.Failed("No TeraBox file id saved for this item")
        }
        val entries = when (val listing = listRootDetailed()) {
            is ListingResult.Ok -> listing.files
            is ListingResult.Failed -> return listing.failure
        }
        val hit = entries.firstOrNull { it.fsId == target }
            ?: return teraBoxFileGoneFailure()
        val thumb = hit.bestThumb
        if (thumb.isEmpty()) {
            return TeraBoxMintOutcome.Failed(
                "TeraBox has no thumbnail for this file",
            )
        }
        return TeraBoxMintOutcome.Success(thumb)
    }

    /**
     * A fresh thumbnail URL for a TeraBox file id, or null when the file is
     * not on the account, the cookie is missing, or the API refused.
     * Callers that can show a reason use [resolveThumbnailDetailed].
     */
    suspend fun resolveThumbnail(fsId: String): String? =
        when (val outcome = resolveThumbnailDetailed(fsId)) {
            is TeraBoxMintOutcome.Success -> outcome.url
            is TeraBoxMintOutcome.Failed -> {
                Log.w(tag, "terabox thumbnail: ${outcome.message}")
                null
            }
        }

    /**
     * A fresh, currently-valid download link (dlink), with the real
     * failure reason attached. Stored dlinks carry an 8h expiry —
     * this is the refresh the video player, the frame decoder and
     * the still-image tile need. Known path first (upload shape),
     * root-listing fs_id lookup as the labelled second method.
     */
    suspend fun resolveDlinkDetailed(
        fsId: String,
        fileName: String = "",
        knownPath: String = "",
    ): TeraBoxMintOutcome {
        if (knownPath.isNotBlank()) {
            val byPath = mintByPathDetailed(knownPath).last()
            if (byPath is TeraBoxMintOutcome.Success) return byPath
            val failure = byPath as TeraBoxMintOutcome.Failed
            if (failure.errno != -9) return failure
            Log.w(
                tag,
                "terabox dlink: path $knownPath gone (errno -9) — " +
                    "second method: root-listing fs_id lookup",
            )
        }
        val entries = when (val listing = listRootDetailed()) {
            is ListingResult.Ok -> listing.files
            is ListingResult.Failed -> return listing.failure
        }
        val path = findInRoot(entries, fsId, fileName)
            ?: return teraBoxFileGoneFailure()
        return when (val metas = fileMetasDetailed(path)) {
            is MetasResult.Failed -> metas.failure
            is MetasResult.Ok -> {
                val dlink = metas.info?.get("dlink")
                    ?.jsonPrimitive?.content.orEmpty()
                if (dlink.isEmpty()) {
                    TeraBoxMintOutcome.Failed(
                        "TeraBox returned no download link for this file",
                    )
                } else {
                    TeraBoxMintOutcome.Success(dlink)
                }
            }
        }
    }

    /**
     * A fresh, currently-valid download link (dlink) for a TeraBox file, or
     * null when unavailable. Callers that can show a reason use
     * [resolveDlinkDetailed].
     */
    suspend fun resolveDlink(fsId: String, fileName: String = ""): String? =
        when (val outcome = resolveDlinkDetailed(fsId, fileName)) {
            is TeraBoxMintOutcome.Success -> outcome.url
            is TeraBoxMintOutcome.Failed -> {
                Log.w(tag, "terabox dlink: ${outcome.message}")
                null
            }
        }

    /**
     * The dlink + best thumbnail for a file at a KNOWN path, in one
     * /api/filemetas call — no root-listing lookup. The uploader calls
     * this right after create with the path it just created: the fresh
     * file is often not in the (cached) root listing yet, so resolving
     * through listRoot returns an empty dlink and the gallery tile shows
     * the broken placeholder (1.0.39). Returns ("", "") when the API
     * refuses, and the caller logs it loudly.
     */
    suspend fun fileLinks(path: String): Pair<String, String> {
        return when (val metas = fileMetasDetailed(path)) {
            is MetasResult.Failed -> {
                Log.w(tag, "terabox fileLinks: ${metas.failure.message}")
                "" to ""
            }
            is MetasResult.Ok -> {
                val dlink = metas.info?.get("dlink")
                    ?.jsonPrimitive?.content.orEmpty()
                dlink to thumbFromInfo(metas.info)
            }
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
        private const val MAX_LISTING_FOLDERS = 1000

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
