package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import com.imgvault.app.data.trash.TelegramDeleteOutcome
import com.imgvault.app.data.trash.TrashLogic
import java.io.File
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
import okhttp3.RequestBody.Companion.asRequestBody

/**
 * Upload a file to Telegram with the Bot API — the same calls the
 * extension uses (`nextgen-extension/src/utils/uploaders.js`
 * `TelegramUploader`, `packages/shared/telegramLimits.js`).
 *
 * The method is decided from the file itself, never a silent fallback:
 *  - mp4    -> `sendVideo` -> public CDN hotlink (Range 206), scraped
 *    from the public channel page. If the CDN url never appears the
 *    just-posted message is removed again and the upload FAILS (no
 *    local-path fallback). A private (numeric) channel has no public
 *    post page, so the watchUrl is stored as the direct link instead.
 *  - images + everything else -> `sendDocument` (byte-faithful;
 *    sendPhoto re-encodes), read back later through getFile — so a
 *    non-mp4 document over 20 MB fails LOUDLY up front naming the
 *    getFile cap instead of uploading a copy that can never be read
 *    back. The 50 MB send cap stays for sendVideo.
 *
 * The returned file_id is the durable handle the gallery row keeps
 * (only Bot API-issued file_ids are durable; Telethon/Pyrogram ones
 * die in ~22h — never refresh them).
 */
class TelegramUploader(private val http: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    data class TelegramUploadResult(
        val fileId: String,
        val messageId: Long,
        val fileName: String,
        /** sendVideo / sendDocument — the method that actually posted. */
        val method: String = "sendDocument",
        /** sendVideo only: the public CDN hotlink (or the post page on a private channel). */
        val directUrl: String = "",
        /** the public post page (t.me/<channel>/<messageId>). */
        val watchUrl: String = "",
        /** sendVideo only: the poster frame from the channel page. */
        val thumbUrl: String = "",
    )

    /**
     * One entry point: mp4 goes out as sendVideo, everything else as
     * sendDocument (`telegramUploadMethod`). The size gate runs first —
     * a file no Telegram method can serve fails before any byte is sent.
     */
    suspend fun upload(
        token: String,
        channelId: String,
        file: File,
        fileName: String,
        mimeType: String = "",
        caption: String = "",
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): TelegramUploadResult {
        assertTelegramUploadSize(file.length(), fileName, mimeType)
        return if (telegramUploadMethod(fileName, mimeType) == "sendVideo") {
            uploadVideo(token, channelId, file, fileName, caption, onProgress)
        } else {
            uploadDocument(token, channelId, file, fileName, mimeType, caption, onProgress)
        }
    }

    suspend fun uploadDocument(
        token: String,
        channelId: String,
        file: File,
        fileName: String,
        mimeType: String = "",
        caption: String = "",
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): TelegramUploadResult = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        }
        if (channelId.isBlank()) {
            throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        }
        val size = file.length()
        // The 20 MB getFile gate: a document over it uploads fine but can
        // never be read back, so it fails here naming the cap — the 50 MB
        // send cap only ever applies to sendVideo mp4s, which never reach
        // this method (see [upload]).
        assertTelegramUploadSize(size, fileName, mimeType)
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", channelId)
            .addFormDataPart("disable_notification", "true")
            .addFormDataPart(
                "document", fileName,
                file.asRequestBody("application/octet-stream".toMediaType()),
            )
            .apply { if (caption.isNotBlank()) addFormDataPart("caption", caption) }
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$token/sendDocument")
            .post(body)
            .build()
        val result = postTelegramMethod(req, "sendDocument")
        val document = result["document"]?.jsonObject
            // Telegram classifies webp uploads sent via sendDocument as
            // STICKERS, so the response carries message.sticker and no
            // message.document — without this fallback the upload throws
            // "returned no file_id" after the post already landed, and a
            // retry posts a duplicate (extension, live 2026-11-19).
            ?: result["sticker"]?.jsonObject
        val fileId = document?.get("file_id")?.jsonPrimitive?.content.orEmpty()
        val messageId = result["message_id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        if (fileId.isEmpty()) {
            throw ImgVaultException("Telegram sendDocument returned no file_id (message $messageId).")
        }
        onProgress(size, size)
        // The post page is the document's stored URL (1.0.70): a
        // scene/audio document row with no watch URL had an empty
        // spz_url and no host-copy link at all. The durable handle
        // stays fileId/messageId; playback skips t.me pages.
        TelegramUploadResult(
            fileId = fileId,
            messageId = messageId,
            fileName = fileName,
            watchUrl = telegramPostPageUrl(channelId, messageId),
        )
    }

    /**
     * mp4 via `sendVideo` + the CDN scrape. The video field carries
     * `supports_streaming` (the extension's `sendTelegramFile` shape);
     * the hotlink is scraped from the public channel page, up to 4
     * attempts — the CDN url takes a moment to appear after the post.
     * A private (numeric) channel has no public page, so the scrape is
     * skipped and the post page is stored as the direct link instead.
     */
    suspend fun uploadVideo(
        token: String,
        channelId: String,
        file: File,
        fileName: String,
        caption: String = "",
        onProgress: suspend (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        scrapeDelayMs: Long = 2000L,
    ): TelegramUploadResult = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        }
        if (channelId.isBlank()) {
            throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        }
        val size = file.length()
        assertTelegramUploadSize(size, fileName, "video/mp4")
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", channelId)
            .addFormDataPart("disable_notification", "true")
            .addFormDataPart("supports_streaming", "true")
            .addFormDataPart(
                "video", fileName,
                file.asRequestBody("video/mp4".toMediaType()),
            )
            .apply { if (caption.isNotBlank()) addFormDataPart("caption", caption) }
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$token/sendVideo")
            .post(body)
            .build()
        val result = postTelegramMethod(req, "sendVideo")
        val video = result["video"]?.jsonObject
        val fileId = video?.get("file_id")?.jsonPrimitive?.content.orEmpty()
        val messageId = result["message_id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        if (fileId.isEmpty()) {
            throw ImgVaultException("Telegram sendVideo returned no file_id (message $messageId).")
        }
        onProgress(size, size)
        val watchUrl = telegramPostPageUrl(channelId, messageId)
        if (isNumericTelegramChannel(channelId)) {
            // A private channel has no public t.me/s page, so no CDN url
            // can ever be scraped for it — the watchUrl is stored as the
            // direct link instead, and the result says so.
            return@withContext TelegramUploadResult(
                fileId = fileId,
                messageId = messageId,
                fileName = fileName,
                method = "sendVideo",
                directUrl = watchUrl,
                watchUrl = watchUrl,
            )
        }
        val media = try {
            val scraped = scrapeTelegramPostMedia(channelId, messageId, scrapeDelayMs = scrapeDelayMs)
            // A poster with no mp4 is the same half-resolved link — the
            // extension throws here WITHOUT deleting the post (its
            // buildProviderResult throw sits outside the cleanup try);
            // Android deletes it too, so a retry stays clean.
            if (scraped.mp4Url.isEmpty()) {
                throw ImgVaultException(
                    "Telegram: video message $messageId has no CDN url - refusing to store a half-resolved link",
                )
            }
            scraped
        } catch (e: Exception) {
            // No CDN url after 4 attempts: remove the just-posted message
            // again so a retry stays clean, then fail loudly — never
            // store a half-resolved link.
            var cleanupNote = ""
            try {
                deleteMessage(token, channelId, messageId)
                cleanupNote = "; posted message $messageId was removed again so a retry stays clean"
            } catch (cleanupError: Exception) {
                cleanupNote = "; cleanup FAILED - message $messageId is still on the channel " +
                    "(${cleanupError.message.orEmpty()})"
            }
            throw ImgVaultException("${e.message.orEmpty()}$cleanupNote")
        }
        TelegramUploadResult(
            fileId = fileId,
            messageId = messageId,
            fileName = fileName,
            method = "sendVideo",
            directUrl = media.mp4Url,
            watchUrl = watchUrl,
            thumbUrl = media.posterUrl,
        )
    }

    /**
     * Scrape the public channel post page for the CDN mp4 + poster.
     * Retries because the CDN url takes a moment to appear after
     * sendVideo; if it never appears this THROWS — there is no silent
     * fallback to a token URL.
     */
    suspend fun scrapeTelegramPostMedia(
        channelId: String,
        messageId: Long,
        attempts: Int = 4,
        scrapeDelayMs: Long = 2000L,
    ): TelegramPostMedia {
        val cleanChannel = channelId.trim().removePrefix("@")
        if (isNumericTelegramChannel(cleanChannel)) {
            throw ImgVaultException(
                "Telegram scrape: channel $cleanChannel is private (numeric id) — it has no " +
                    "public t.me/s page, so no CDN url can be scraped for message $messageId",
            )
        }
        val pageUrl = "https://t.me/s/$cleanChannel/$messageId"
        var lastReason = "not fetched"
        repeat(attempts) { attempt ->
            if (attempt > 0 && scrapeDelayMs > 0) delay(scrapeDelayMs)
            val html = try {
                val req = Request.Builder()
                    .url(pageUrl)
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastReason = "HTTP ${resp.code}"
                        return@use null
                    }
                    resp.body?.string().orEmpty()
                }
            } catch (e: Exception) {
                lastReason = e.message.orEmpty()
                null
            } ?: return@repeat
            val media = parseTelegramPostMedia(html, cleanChannel, messageId)
            if (media != null) return media
            lastReason = "no cdn urls found in post segment"
        }
        throw ImgVaultException(
            "Telegram scrape: no media CDN url for $cleanChannel/$messageId after $attempts attempt(s) " +
                "($pageUrl). last reason: $lastReason",
        )
    }

    /** POST one Bot API method; a non-ok answer throws naming the method + description. */
    private fun postTelegramMethod(req: Request, method: String): JsonObject {
        val respBody = http.newCall(req).execute().use { it.body?.string().orEmpty() }
        val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
            ?: throw ImgVaultException("Telegram $method answered with something that is not JSON.")
        if (root["ok"]?.jsonPrimitive?.content != "true") {
            throw ImgVaultException(
                "Telegram refused the upload: " +
                    (root["description"]?.jsonPrimitive?.content.orEmpty().ifBlank { "unknown error" }),
            )
        }
        return root["result"]?.jsonObject
            ?: throw ImgVaultException("Telegram $method answered ok but with no result.")
    }

    /**
     * Delete one channel post (`deleteMessage`) — the only way the Bot API
     * removes a Telegram copy. The error description decides the outcome
     * ([TrashLogic.classifyTelegramDelete]): "message to delete not found"
     * is verifiable absence, "message can't be deleted" is the 48h window
     * (Android has no native host to ask, so the caller throws and the row
     * stays — see `HostDeleter`).
     */
    suspend fun deleteMessage(
        token: String,
        channelId: String,
        messageId: Long,
    ): TelegramDeleteOutcome = withContext(Dispatchers.IO) {
        if (token.isBlank()) {
            throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
        }
        if (channelId.isBlank()) {
            throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        }
        val body = FormBody.Builder()
            .add("chat_id", channelId)
            .add("message_id", messageId.toString())
            .build()
        val req = Request.Builder()
            .url("https://api.telegram.org/bot$token/deleteMessage")
            .post(body)
            .build()
        val respBody = http.newCall(req).execute().use { it.body?.string().orEmpty() }
        parseDeleteMessageResponse(respBody)
    }

    /**
     * Every MEDIA post id in a public channel (parity #15 Resolve)
     * — the extension's `listTelegramPosts`: walk `t.me/s/<channel>`
     * preview pages backward with `?before=<oldest id>`, keep
     * `data-post="<channel>/<id>"` markers whose segment carries
     * media, skip service posts. Fails LOUD on HTTP/network errors
     * and on the page cap — a truncated listing would misreport
     * older posts as missing/extra. A private (numeric) channel
     * throws naming the cause; the caller renders orphans unknown.
     */
    suspend fun listChannelPostIds(
        channelId: String,
        maxPages: Int = 400,
        onProgress: (String) -> Unit = {},
    ): Set<Long> = withContext(Dispatchers.IO) {
        val cleanChannel = channelId.trim().removePrefix("@")
        if (cleanChannel.isEmpty()) {
            throw ImgVaultException("No Telegram channel is configured — add it in Settings.")
        }
        if (isNumericTelegramChannel(cleanChannel)) {
            throw ImgVaultException(
                "Telegram channel listing: channel $cleanChannel is private (numeric id) — " +
                    "it has no public t.me/s page to enumerate",
            )
        }
        val ids = linkedSetOf<Long>()
        var before = ""
        var exhausted = false
        for (page in 1..maxPages) {
            val url = "https://t.me/s/$cleanChannel?" +
                (if (before.isNotEmpty()) "before=$before&" else "") +
                "fresh=${System.currentTimeMillis()}"
            val html = try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0")
                    .header("Cache-Control", "no-cache")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw ImgVaultException(
                            "Telegram channel listing: HTTP ${resp.code} for " +
                                "t.me/s/$cleanChannel (channel missing, renamed, or not public?)",
                        )
                    }
                    resp.body?.string().orEmpty()
                }
            } catch (error: ImgVaultException) {
                throw error
            } catch (error: Exception) {
                throw ImgVaultException(
                    "Telegram channel listing: network error — " +
                        (error.message ?: error::class.java.simpleName),
                )
            }
            val parsed = parseTelegramChannelPage(html, cleanChannel)
            if (parsed.allIds.isEmpty()) {
                exhausted = true
                break
            }
            ids += parsed.mediaIds
            onProgress("Reading Telegram channel history… page $page, ${ids.size} media posts")
            val oldest = parsed.allIds.minOrNull() ?: break
            if (before.isNotEmpty() && oldest >= before.toLong()) {
                exhausted = true
                break
            }
            before = oldest.toString()
        }
        if (!exhausted) {
            throw ImgVaultException(
                "Telegram channel listing hit the $maxPages-page cap with more history " +
                    "to read — refusing to return a truncated integrity list " +
                    "(it would misreport older posts).",
            )
        }
        ids
    }

    /**
     * Is one public post page alive? The listing page is
     * Fastly-cached and can lag a post by minutes, so a ref absent
     * from the listing is broken only when its own post page also
     * lacks it. A network/5xx probe failure is UNVERIFIED, never
     * gone — an outage is not data loss.
     */
    suspend fun probePostPage(channelId: String, messageId: Long): TelegramPostProbe =
        withContext(Dispatchers.IO) {
            val cleanChannel = channelId.trim().removePrefix("@")
            if (isNumericTelegramChannel(cleanChannel)) {
                return@withContext TelegramPostProbe.Unverified(
                    "private channel — the post page cannot be probed",
                )
            }
            val pageUrl = "https://t.me/s/$cleanChannel/$messageId"
            try {
                val req = Request.Builder()
                    .url(pageUrl)
                    .header("User-Agent", "Mozilla/5.0")
                    .header("Cache-Control", "no-cache")
                    .build()
                http.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 404 || resp.code == 410 -> TelegramPostProbe.Gone
                        !resp.isSuccessful -> TelegramPostProbe.Unverified(
                            "post page probe answered HTTP ${resp.code}",
                        )
                        else -> {
                            val html = resp.body?.string().orEmpty()
                            if ("data-post=\"$cleanChannel/$messageId\"" in html) {
                                TelegramPostProbe.Alive
                            } else {
                                TelegramPostProbe.Gone
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                TelegramPostProbe.Unverified(
                    "post page probe failed: ${error.message ?: error::class.java.simpleName}",
                )
            }
        }

    /**
     * Bot API `getFile` existence probe (parity #15 Resolve). The
     * over-20 MB gate ("file is too big") is UNVERIFIED, never
     * broken — the file exists, the Bot API just refuses to
     * describe it. "invalid file id" is broken. Network/5xx is
     * unverified. The token rides the URL path and is never logged
     * or echoed in a message.
     */
    suspend fun probeFileId(token: String, fileId: String): TelegramFileProbe =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) {
                throw ImgVaultException("No Telegram bot token is configured — add it in Settings.")
            }
            if (fileId.isBlank()) {
                return@withContext TelegramFileProbe.Broken("no file id stored")
            }
            val body = FormBody.Builder().add("file_id", fileId).build()
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$token/getFile")
                .post(body)
                .build()
            val respBody = try {
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.code >= 500) {
                        return@withContext TelegramFileProbe.Unverified(
                            "Telegram getFile answered HTTP ${resp.code}",
                        )
                    }
                    text
                }
            } catch (error: Exception) {
                return@withContext TelegramFileProbe.Unverified(
                    "Telegram getFile unreachable: ${error.message ?: error::class.java.simpleName}",
                )
            }
            parseTelegramGetFileProbe(respBody)
        }

    companion object {
        /**
         * Bot API send cap — kept for callers that still name it; the
         * live gate is [assertTelegramUploadSize] in TelegramLimits.kt,
         * which applies 50 MB to sendVideo mp4s and the 20 MB getFile
         * gate to everything else.
         */
        const val TELEGRAM_UPLOAD_CAP_BYTES: Long = TELEGRAM_UPLOAD_MAX_BYTES
    }
}

/** The CDN mp4 + poster scraped off a public channel post page. */
data class TelegramPostMedia(val mp4Url: String, val posterUrl: String)

/**
 * A channel stored as a number (bare `3959088547` or `-1003959088547`)
 * is a PRIVATE channel: it has no username, no public t.me/s page,
 * and its post links use the `t.me/c/<bare-id>/<messageId>` form.
 */
fun isNumericTelegramChannel(channel: String): Boolean {
    val clean = channel.trim().removePrefix("@")
    return Regex("^-?\\d+$").matches(clean)
}

/** Bare numeric id for a numeric channel (`-1003959088547` -> `3959088547`). */
fun telegramChannelBareId(channel: String): String {
    val clean = channel.trim().removePrefix("@")
    if (!Regex("^-?\\d+$").matches(clean)) return ""
    return clean.removePrefix("-100").removePrefix("-")
}

/** The public post page for a message — `t.me/<channel>/<id>`, or `t.me/c/<bare-id>/<id>` for a private channel. */
fun telegramPostPageUrl(channel: String, messageId: Long): String {
    val clean = channel.trim().removePrefix("@")
    if (clean.isEmpty() || messageId == 0L) return ""
    return if (isNumericTelegramChannel(clean)) {
        "https://t.me/c/${telegramChannelBareId(clean)}/$messageId"
    } else {
        "https://t.me/$clean/$messageId"
    }
}

/**
 * Pure parse of one public channel post page: the `data-post=
 * "<channel>/<id>"` marker, then the `https://cdn*.telesco.pe/...`
 * urls inside that post — the first `.mp4` is the hotlink, the first
 * non-mp4 is the poster. Null when the post is not on the page yet
 * (the scrape retries) or carries no CDN url.
 */
fun parseTelegramPostMedia(html: String, channel: String, messageId: Long): TelegramPostMedia? {
    val marker = "data-post=\"$channel/$messageId\""
    val start = html.indexOf(marker)
    if (start == -1) return null
    val end = html.indexOf("data-post=", start + marker.length)
    val segment = html.substring(start, if (end > start) end else html.length)
    val urls = Regex("""https://cdn\d*\.telesco\.pe/[^\s"'<>\\]+""").findAll(segment).map { it.value }.toList()
    val mp4Url = urls.firstOrNull { ".mp4" in it }.orEmpty()
    val posterUrl = urls.firstOrNull { ".mp4" !in it }.orEmpty()
    if (mp4Url.isEmpty() && posterUrl.isEmpty()) return null
    return TelegramPostMedia(mp4Url = mp4Url, posterUrl = posterUrl)
}

/**
 * Pure parse of a Bot API `deleteMessage` answer — the description
 * decides the outcome ([TrashLogic.classifyTelegramDelete]). Pinned by
 * `TelegramUploaderTest`: the "message to delete not found" body is the
 * 48h retry-release path — a post the user deleted by hand in the
 * channel answers exactly that, maps to AlreadyGone, and
 * `HostDeleter.deleteTelegramPost` lets the row delete go ahead instead
 * of throwing and keeping it in trash forever.
 */
fun parseDeleteMessageResponse(respBody: String): TelegramDeleteOutcome {
    val json = Json { ignoreUnknownKeys = true }
    val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
        ?: return TelegramDeleteOutcome.Failed(
            "Telegram deleteMessage answered with something that is not JSON.",
        )
    if (root["ok"]?.jsonPrimitive?.content == "true") {
        return TelegramDeleteOutcome.Deleted
    }
    val description = root["description"]?.jsonPrimitive?.content.orEmpty()
    return TrashLogic.classifyTelegramDelete(description)
}

/** one public channel preview page: every post id + the media subset */
data class TelegramChannelPage(
    val allIds: List<Long>,
    val mediaIds: List<Long>,
)

/**
 * Pure parse of one `t.me/s/<channel>` preview page (parity #15):
 * `data-post="<channel>/<id>"` markers, a post counting as media
 * when its segment carries a media widget class or a telesco CDN
 * url. Service posts (joins, "channel created") are in [allIds]
 * for cursor maths but never in [mediaIds].
 */
fun parseTelegramChannelPage(html: String, channel: String): TelegramChannelPage {
    val cleanChannel = channel.trim().removePrefix("@")
    val pattern = Regex(
        """data-post="${Regex.escape(cleanChannel)}/(\d+)"""",
    )
    val matches = pattern.findAll(html).toList()
    val allIds = mutableListOf<Long>()
    val mediaIds = mutableListOf<Long>()
    for ((index, match) in matches.withIndex()) {
        val id = match.groupValues[1].toLongOrNull() ?: continue
        allIds += id
        val segmentEnd = matches.getOrNull(index + 1)?.range?.first ?: html.length
        val segment = html.substring(match.range.first, segmentEnd)
        val isMedia =
            Regex("""tgme_widget_message_(photo|video|document|animation|sticker|voice)""")
                .containsMatchIn(segment) ||
                Regex("""cdn\d*\.telesco\.pe""").containsMatchIn(segment)
        if (isMedia) mediaIds += id
    }
    return TelegramChannelPage(allIds = allIds, mediaIds = mediaIds)
}

/** post-page existence verdict — unverified is never read as gone */
sealed interface TelegramPostProbe {
    data object Alive : TelegramPostProbe
    data object Gone : TelegramPostProbe
    data class Unverified(val reason: String) : TelegramPostProbe
}

/** getFile existence verdict — the 20 MB gate is unverified, never broken */
sealed interface TelegramFileProbe {
    data class Found(val fileSizeBytes: Long?) : TelegramFileProbe
    data class Broken(val reason: String) : TelegramFileProbe
    data class Unverified(val reason: String) : TelegramFileProbe
}

/**
 * Pure parse of a Bot API `getFile` answer for Resolve: ok ⇒ found
 * (existence is proven even when the file is over the read-back
 * cap), "file is too big" ⇒ unverified, any other refusal ⇒
 * broken with Telegram's description named.
 */
fun parseTelegramGetFileProbe(respBody: String): TelegramFileProbe {
    val json = Json { ignoreUnknownKeys = true }
    val root = runCatching { json.parseToJsonElement(respBody).jsonObject }.getOrNull()
        ?: return TelegramFileProbe.Unverified(
            "Telegram getFile answered with something that is not JSON",
        )
    if (root["ok"]?.jsonPrimitive?.content == "true") {
        val size = root["result"]?.jsonObject?.get("file_size")
            ?.jsonPrimitive?.content?.toLongOrNull()
        return TelegramFileProbe.Found(size)
    }
    val description = root["description"]?.jsonPrimitive?.content.orEmpty()
        .ifBlank { "unknown error" }
    return if (Regex("""file is too big|getFile gate""", RegexOption.IGNORE_CASE)
            .containsMatchIn(description)
    ) {
        TelegramFileProbe.Unverified(
            "over the Bot API 20 MB getFile gate — the file exists but " +
                "cannot be verified from Android (no MTProto session)",
        )
    } else {
        TelegramFileProbe.Broken("Telegram getFile refused the stored file id: $description")
    }
}
