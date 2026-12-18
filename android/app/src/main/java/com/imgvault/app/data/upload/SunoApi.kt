package com.imgvault.app.data.upload

import android.util.Log
import com.imgvault.app.core.neon.asJsonListOrEmpty
import com.imgvault.app.core.neon.asJsonObjectOrEmpty
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.data.ImgVaultException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Suno resolve (parity #9) — a Kotlin port of the extension's
 * `nextgen-extension/src/utils/sunoApi.js`, which stays the source
 * of truth for the tiers and the decrypt shape.
 *
 * yt-dlp refuses Suno URLs (AI-generation liability policy), so a
 * Suno link that fails that way resolves through Suno's own studio
 * API instead, labelled at every step — never a silent fallback:
 *
 * 1. `[suno-resolve]` (2nd method): clip lookup; a usable
 *    `video_url` is the direct MP4.
 * 2. With a session token (`__session` cookie, when the phone or
 *    the synced desktop session carries one): the sanctioned
 *    official download endpoint, polled while Suno renders.
 * 3. `[suno-encrypted]` (3rd method): the encrypted audio stream,
 *    decrypted locally with the key Suno's playback license
 *    endpoint hands the player (anonymous guest token included).
 *
 * A plain `audio_url` is never returned as a downloadable target —
 * it only appears in the loud failure reasons, exactly like the
 * extension. CDN URLs are never guessed.
 */

const val SUNO_STUDIO_API = "https://studio-api-prod.suno.com"
const val SUNO_ENCRYPTED_ENCODING = "1.0.0"

private val SUNO_DOMAINS_RE =
    Regex("""(^|\.)(suno\.(?:com|ai)|sunoai\.ai)$""", RegexOption.IGNORE_CASE)

private const val SUNO_UUID =
    "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

fun isSunoHost(hostname: String): Boolean =
    SUNO_DOMAINS_RE.containsMatchIn(hostname.trim())

/**
 * `sunoApi.js` `extractSunoSongId`: /song|/s|/embed|/clip/<uuid>,
 * ?clipId=/?id=<uuid>, /<uuid>.<media ext>, or a bare uuid in the
 * pathname — on a Suno host only.
 */
fun extractSunoSongId(url: String): String? {
    val parsed = runCatching { URL(url) }.getOrNull() ?: return null
    if (!isSunoHost(parsed.host)) return null
    val path = parsed.path.orEmpty()
    Regex(
        """/(?:song|s|embed|clip)/($SUNO_UUID)""",
        RegexOption.IGNORE_CASE,
    ).find(path)?.let { return it.groupValues[1].lowercase() }
    val params = parsed.query.orEmpty().split('&').mapNotNull { part ->
        val eq = part.indexOf('=')
        if (eq < 0) {
            null
        } else {
            part.substring(0, eq) to runCatching {
                URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            }.getOrDefault(part.substring(eq + 1))
        }
    }.toMap()
    val queryId = params["clipId"] ?: params["id"]
    if (queryId != null && Regex("^$SUNO_UUID$", RegexOption.IGNORE_CASE).matches(queryId)) {
        return queryId.lowercase()
    }
    Regex(
        """/($SUNO_UUID)\.(?:mp4|mp3|m4a|webm|wav)""",
        RegexOption.IGNORE_CASE,
    ).find(path)?.let { return it.groupValues[1].lowercase() }
    Regex("($SUNO_UUID)", RegexOption.IGNORE_CASE).find(path)?.let {
        return it.groupValues[1].lowercase()
    }
    return null
}

/** `sunoApi.js` `isSunoUrl`. */
fun isSunoUrl(url: String): Boolean = extractSunoSongId(url) != null

/** the `__session` token out of collected cookies, Suno domains first */
fun pickSunoSessionToken(cookies: List<BrowserCookie>): String {
    val sessions = cookies.filter {
        it.name == "__session" && it.value.isNotBlank()
    }
    if (sessions.isEmpty()) return ""
    val suno = sessions.firstOrNull { isSunoHost(it.domain.removePrefix(".")) }
    return (suno ?: sessions.first()).value.trim()
}

data class SunoMediaEntry(
    val url: String = "",
    val encoding: String = "",
    val contentType: String = "",
)

data class SunoClip(
    val songId: String,
    val pageTitle: String,
    val thumbnailUrl: String = "",
    val videoUrl: String = "",
    val audioUrl: String = "",
    val mediaEntries: List<SunoMediaEntry> = emptyList(),
)

fun buildSunoPageTitle(title: String, displayName: String, handle: String, songId: String): String {
    val cleanTitle = title.trim()
    val artist = displayName.trim().ifEmpty { handle.trim() }
    return when {
        cleanTitle.isNotEmpty() && artist.isNotEmpty() -> "$cleanTitle - $artist"
        cleanTitle.isNotEmpty() -> cleanTitle
        else -> "Suno [$songId]"
    }
}

private fun isHttpUrl(value: String): Boolean =
    value.trim().startsWith("http://", ignoreCase = true) ||
        value.trim().startsWith("https://", ignoreCase = true)

fun isUsableSunoMediaUrl(value: String): Boolean =
    isHttpUrl(value) &&
        !Regex("""/api/forbidden(?:[/?#]|$)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(value.trim())

fun parseSunoClip(root: JsonObject, songId: String): SunoClip {
    val entries = root["media_urls"].asJsonListOrEmpty().map { entry ->
        val obj = entry.asJsonObjectOrEmpty()
        SunoMediaEntry(
            url = obj["url"].asTextOrEmpty(),
            encoding = obj["encoding"].asTextOrEmpty(),
            contentType = obj["content_type"].asTextOrEmpty(),
        )
    }
    val thumb = root["image_large_url"].asTextOrEmpty()
        .takeIf { isHttpUrl(it) }
        ?: root["image_url"].asTextOrEmpty().takeIf { isHttpUrl(it) }
        ?: ""
    return SunoClip(
        songId = songId,
        pageTitle = buildSunoPageTitle(
            root["title"].asTextOrEmpty(),
            root["display_name"].asTextOrEmpty(),
            root["handle"].asTextOrEmpty(),
            songId,
        ),
        thumbnailUrl = thumb.trim(),
        videoUrl = root["video_url"].asTextOrEmpty().trim(),
        audioUrl = root["audio_url"].asTextOrEmpty().trim(),
        mediaEntries = entries,
    )
}

/** the encrypted stream entry, when the clip carries one with a URL */
fun pickSunoEncryptedMedia(clip: SunoClip): SunoMediaEntry? =
    clip.mediaEntries.firstOrNull {
        it.encoding == SUNO_ENCRYPTED_ENCODING && isHttpUrl(it.url)
    }

/** `sanitized title [songId].ext` — the extension's output name shape */
fun sunoFileName(pageTitle: String, songId: String, extension: String): String {
    val base = sanitizeMediaFileName(pageTitle).ifBlank { "Suno" }
    val withId = if (base.contains("[$songId]")) base else "$base [$songId]"
    return "$withId.$extension"
}

/** one official-download poll answer */
sealed interface SunoDownloadPoll {
    data class Ready(val downloadUrl: String) : SunoDownloadPoll
    data object Processing : SunoDownloadPoll
    data class Refused(val reason: String) : SunoDownloadPoll
}

fun parseSunoDownloadResponse(root: JsonObject): SunoDownloadPoll {
    val ok = root["ok"].asTextOrEmpty() == "true"
    val status = root["status"].asTextOrEmpty()
    val downloadUrl = root["download_url"].asTextOrEmpty().trim()
    if (ok && status == "ready" && isUsableSunoMediaUrl(downloadUrl)) {
        return SunoDownloadPoll.Ready(downloadUrl)
    }
    if (ok && status == "processing") return SunoDownloadPoll.Processing
    val message = listOf(
        root["message"].asTextOrEmpty(),
        root["detail"].asTextOrEmpty(),
    ).filter { it.isNotBlank() }.joinToString(" ").trim()
    val reasonCode = root["reason"].asTextOrEmpty()
        .takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
    return SunoDownloadPoll.Refused(
        (message.ifEmpty { "Download denied" } + reasonCode).trim(),
    )
}

/** the loud failure enumeration — every tier that did not yield a file, named */
fun sunoFailureReasons(
    clip: SunoClip,
    downloadRefusal: String,
    hasToken: Boolean,
): List<String> {
    val reasons = mutableListOf("video_url is empty")
    val forbiddenAudio = clip.audioUrl.isEmpty() ||
        Regex("""/api/forbidden(?:[/?#]|$)""", RegexOption.IGNORE_CASE)
            .containsMatchIn(clip.audioUrl)
    when {
        forbiddenAudio -> reasons += "audio_url is forbidden (/api/forbidden)"
        isUsableSunoMediaUrl(clip.audioUrl) ->
            reasons += "audio_url exists without an MP4 video stream"
    }
    val encodings = clip.mediaEntries.map { it.encoding }
        .filter { it.isNotBlank() }.distinct()
    if (encodings.isNotEmpty()) {
        reasons += "stream is DRM-protected (encoding ${encodings.joinToString(", ")})"
    }
    when {
        downloadRefusal.isNotEmpty() ->
            reasons += "official MP4 download endpoint refused: $downloadRefusal"
        !hasToken ->
            reasons += "no Suno __session cookie was found"
    }
    return reasons
}

/** what a Suno link resolved to — the tier is part of the value, never implied */
sealed interface SunoResolveTarget {
    val songId: String
    val pageTitle: String
    val fileName: String
    val thumbnailUrl: String
    val sourceKind: String

    data class Direct(
        override val songId: String,
        override val pageTitle: String,
        override val fileName: String,
        override val thumbnailUrl: String,
        override val sourceKind: String,
        val mediaUrl: String,
    ) : SunoResolveTarget

    data class Encrypted(
        override val songId: String,
        override val pageTitle: String,
        override val fileName: String,
        override val thumbnailUrl: String,
        val mediaUrl: String,
        val contentType: String,
    ) : SunoResolveTarget {
        override val sourceKind: String = "encrypted_media"
    }
}

/**
 * The tier order, pure apart from the injected official-download
 * poll: usable video_url → official download (token only, polled)
 * → encrypted stream → loud failure naming every tier.
 */
suspend fun resolveSunoTarget(
    clip: SunoClip,
    hasToken: Boolean,
    maxDownloadPolls: Int = 5,
    pollIntervalMs: Long = 1500L,
    downloadAttempt: suspend (Int) -> SunoDownloadPoll = {
        SunoDownloadPoll.Refused("not attempted")
    },
    sleep: suspend (Long) -> Unit = { delay(it) },
): SunoResolveTarget {
    if (isUsableSunoMediaUrl(clip.videoUrl)) {
        return SunoResolveTarget.Direct(
            songId = clip.songId,
            pageTitle = clip.pageTitle,
            fileName = sunoFileName(clip.pageTitle, clip.songId, "mp4"),
            thumbnailUrl = clip.thumbnailUrl,
            sourceKind = "video_url",
            mediaUrl = clip.videoUrl,
        )
    }
    var downloadRefusal = ""
    if (hasToken) {
        val polls = maxOf(1, maxDownloadPolls)
        for (attempt in 0 until polls) {
            when (val poll = downloadAttempt(attempt)) {
                is SunoDownloadPoll.Ready -> return SunoResolveTarget.Direct(
                    songId = clip.songId,
                    pageTitle = clip.pageTitle,
                    fileName = sunoFileName(clip.pageTitle, clip.songId, "mp4"),
                    thumbnailUrl = clip.thumbnailUrl,
                    sourceKind = "official_download",
                    mediaUrl = poll.downloadUrl,
                )
                SunoDownloadPoll.Processing -> {
                    if (attempt < polls - 1) {
                        sleep(pollIntervalMs)
                    } else {
                        downloadRefusal =
                            "Suno is still rendering the MP4 download " +
                                "(status: processing); retry in a few seconds"
                    }
                }
                is SunoDownloadPoll.Refused -> {
                    downloadRefusal = poll.reason
                    break
                }
            }
        }
    }
    pickSunoEncryptedMedia(clip)?.let { media ->
        return SunoResolveTarget.Encrypted(
            songId = clip.songId,
            pageTitle = clip.pageTitle,
            fileName = sunoFileName(clip.pageTitle, clip.songId, "m4a"),
            thumbnailUrl = clip.thumbnailUrl,
            mediaUrl = media.url.trim(),
            contentType = media.contentType.ifBlank { "audio/mp4" },
        )
    }
    val reasons = sunoFailureReasons(clip, downloadRefusal, hasToken)
    throw ImgVaultException(
        "Suno provides no downloadable MP4 for \"${clip.pageTitle}\" " +
            "(${clip.songId}): ${reasons.joinToString("; ")}.",
    )
}

// --- the encrypted-clip decrypt (sunoApi.js decryptSunoEncryptedClip) ---

/**
 * Unwrap one license blob: base64 `[12-byte GCM IV][ciphertext+tag]`,
 * AES-GCM keyed by SHA-256(material), AAD = UTF-8(songId). The
 * result must be the 16-byte CTR key / IV — anything else is a
 * loud failure, never a guessed key.
 */
fun unwrapSunoLicenseBlob(blobBase64: String, material: String, songId: String): ByteArray {
    val blob = try {
        Base64.getDecoder().decode(blobBase64.trim())
    } catch (error: IllegalArgumentException) {
        throw ImgVaultException("Suno license blob is not valid base64.", error)
    }
    if (blob.size <= 12) {
        throw ImgVaultException(
            "Suno license blob is only ${blob.size} bytes — too short to unwrap.",
        )
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(
        Cipher.DECRYPT_MODE,
        SecretKeySpec(digest, "AES"),
        GCMParameterSpec(128, blob.copyOfRange(0, 12)),
    )
    cipher.updateAAD(songId.toByteArray(Charsets.UTF_8))
    val plain = try {
        cipher.doFinal(blob.copyOfRange(12, blob.size))
    } catch (error: Exception) {
        throw ImgVaultException(
            "Suno license unwrap failed — the guest/session token does " +
                "not match this clip's license.",
            error,
        )
    }
    if (plain.size != 16) {
        throw ImgVaultException(
            "Suno license unwrap returned ${plain.size} bytes, expected 16.",
        )
    }
    return plain
}

/** true when the plaintext carries the MP4 `ftyp` box at offset 4 */
fun sunoPlaintextHasFtyp(head: ByteArray): Boolean =
    head.size >= 8 &&
        head[4] == 'f'.code.toByte() &&
        head[5] == 't'.code.toByte() &&
        head[6] == 'y'.code.toByte() &&
        head[7] == 'p'.code.toByte()

/**
 * AES-CTR decrypt a stream (128-bit big-endian counter — Java's
 * AES/CTR increments the whole IV as one big-endian integer, the
 * same counter Suno's player uses). The ftyp box is verified as
 * soon as 8 plaintext bytes exist; a wrong key fails there, not
 * after the whole song downloaded. Returns plaintext bytes written.
 */
fun decryptSunoCtrStream(
    input: InputStream,
    output: OutputStream,
    ctrKey: ByteArray,
    ctrIv: ByteArray,
    onBytes: (Long) -> Unit = {},
): Long {
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    cipher.init(
        Cipher.DECRYPT_MODE,
        SecretKeySpec(ctrKey, "AES"),
        IvParameterSpec(ctrIv),
    )
    val buffer = ByteArray(64 * 1024)
    var written = 0L
    var head = ByteArray(0)
    fun emit(plain: ByteArray?) {
        if (plain == null || plain.isEmpty()) return
        if (head.size < 8) {
            head += plain.copyOf(minOf(plain.size, 8 - head.size))
            if (head.size == 8 && !sunoPlaintextHasFtyp(head)) {
                throw ImgVaultException(
                    "Suno decryption produced no MP4 container (expected a " +
                        "ftyp box at offset 4) — the license key did not match.",
                )
            }
        }
        output.write(plain)
        written += plain.size
        onBytes(written)
    }
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        emit(cipher.update(buffer, 0, count))
    }
    emit(cipher.doFinal())
    if (written < 8 || !sunoPlaintextHasFtyp(head)) {
        throw ImgVaultException(
            "Suno decryption produced only $written bytes with no MP4 " +
                "container — the encrypted stream was truncated or wrong.",
        )
    }
    return written
}

/** in-memory CTR decrypt for tests / small payloads */
fun decryptSunoCtrBytes(bytes: ByteArray, ctrKey: ByteArray, ctrIv: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    decryptSunoCtrStream(bytes.inputStream(), out, ctrKey, ctrIv)
    return out.toByteArray()
}

/**
 * The Suno studio API over OkHttp. [authToken] is the `__session`
 * cookie value when one exists; it rides only to Suno's API host,
 * never to the media CDN, and never into a log or message.
 */
class SunoApi(private val http: OkHttpClient) {

    private val tag = "ImgVault"

    suspend fun resolve(
        url: String,
        authToken: String,
        onProgress: (String) -> Unit = {},
    ): SunoResolveTarget {
        val songId = extractSunoSongId(url)
            ?: throw ImgVaultException("Could not extract Suno song UUID from URL: $url")
        val token = authToken.trim()
        onProgress("[suno-resolve] reading clip metadata (2nd method)")
        val clip = fetchClip(songId, token)
        return resolveSunoTarget(
            clip = clip,
            hasToken = token.isNotEmpty(),
            downloadAttempt = { attempt ->
                onProgress(
                    "[suno-resolve] official download endpoint, " +
                        "attempt ${attempt + 1} of 5 (2nd method)",
                )
                officialDownloadAttempt(songId, token)
            },
        ).also { target ->
            Log.w(
                tag,
                "link extraction: [suno-resolve] ${target.sourceKind} " +
                    "for $songId — 2nd method in use",
            )
        }
    }

    private suspend fun fetchClip(songId: String, token: String): SunoClip {
        val (code, body) = requestJson(
            url = "$SUNO_STUDIO_API/api/clip/$songId",
            token = token,
            timeoutMs = 8_000L,
        )
        if (code !in 200..299) {
            val detail = errorDetail(body)
            throw ImgVaultException(
                "Suno clip API returned HTTP $code for $songId" +
                    if (detail.isNotEmpty()) ": $detail" else "",
            )
        }
        val root = parseJsonObject(body)
            ?: throw ImgVaultException(
                "Suno clip API returned invalid JSON for $songId",
            )
        if (root.isEmpty()) {
            throw ImgVaultException("Suno clip API returned an empty payload for $songId")
        }
        return parseSunoClip(root, songId)
    }

    private suspend fun officialDownloadAttempt(
        songId: String,
        token: String,
    ): SunoDownloadPoll {
        val (code, body) = try {
            requestJson(
                url = "$SUNO_STUDIO_API/api/download/clip/$songId?format=mp4",
                token = token,
                timeoutMs = 8_000L,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return SunoDownloadPoll.Refused(
                "request failed (${error.message ?: error::class.java.simpleName})",
            )
        }
        if (code !in 200..299) {
            val detail = errorDetail(body)
            return SunoDownloadPoll.Refused(
                if (code == 401) {
                    "HTTP 401 (${detail.ifEmpty { "Unauthorized — Suno __session cookie may be expired" }})"
                } else {
                    "HTTP $code" + if (detail.isNotEmpty()) ": $detail" else ""
                },
            )
        }
        val root = parseJsonObject(body)
            ?: return SunoDownloadPoll.Refused("invalid JSON response")
        return parseSunoDownloadResponse(root)
    }

    /** download a direct MP4 target into [dest], refusing HTML/empty */
    suspend fun downloadDirect(
        target: SunoResolveTarget.Direct,
        dest: File,
        onProgress: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        onProgress("[suno-resolve] downloading the MP4 (2nd method)")
        val request = Request.Builder().url(target.mediaUrl)
            .header("User-Agent", LinkMediaExtractor.DESKTOP_UA)
            .get()
            .build()
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw ImgVaultException(
                        "Suno media download failed: HTTP ${response.code} " +
                            "from the media host.",
                    )
                }
                if (response.header("Content-Type").orEmpty()
                        .contains("text/html", ignoreCase = true)
                ) {
                    throw ImgVaultException(
                        "Suno media link returned a page, not an MP4 file.",
                    )
                }
                val body = response.body ?: throw ImgVaultException(
                    "Suno media download failed: empty response.",
                )
                body.byteStream().use { input ->
                    FileOutputStream(part).use { output -> input.copyTo(output) }
                }
            }
            if (!part.isFile || part.length() <= 0L) {
                throw ImgVaultException("Suno media download failed: the file is empty.")
            }
            val head = part.inputStream().use { it.readNBytesCompat(8) }
            if (!sunoPlaintextHasFtyp(head)) {
                throw ImgVaultException(
                    "Suno media download produced no MP4 container " +
                        "(no ftyp box) — refusing to save it as a song.",
                )
            }
            dest.parentFile?.mkdirs()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            dest
        } catch (error: Exception) {
            part.delete()
            throw error
        }
    }

    /**
     * The 3rd method: playback license → unwrap → stream-decrypt the
     * encrypted blob into [dest] (.m4a). The partial file is deleted
     * on any failure; Suno cookies never reach the media CDN.
     */
    suspend fun downloadEncrypted(
        target: SunoResolveTarget.Encrypted,
        dest: File,
        authToken: String,
        onProgress: (String) -> Unit = {},
    ): File {
        val token = authToken.trim()
        onProgress("[suno-encrypted] requesting the playback license (3rd method)")
        val rightsBody = buildJsonObject {
            put("content_params", buildJsonObject {
                put("content_id", target.songId)
                put("content_type", "clip")
            })
        }.toString()
        val (code, body) = requestJson(
            url = "$SUNO_STUDIO_API/api/mango/rights",
            token = token,
            timeoutMs = 15_000L,
            postJson = rightsBody,
        )
        if (code !in 200..299) {
            val detail = errorDetail(body)
            throw ImgVaultException(
                "Suno license endpoint returned HTTP $code" +
                    if (detail.isNotEmpty()) ": $detail" else "",
            )
        }
        val rights = parseJsonObject(body)
            ?: throw ImgVaultException("Suno license endpoint returned invalid JSON")
        val material = rights["glt"].asTextOrEmpty().trim().ifEmpty { token }
        if (material.isEmpty()) {
            throw ImgVaultException(
                "Suno license response carried no guest token and no " +
                    "session token was available.",
            )
        }
        val keyBlob = rights["key"].asTextOrEmpty()
        val ivBlob = rights["iv"].asTextOrEmpty()
        if (keyBlob.isEmpty() || ivBlob.isEmpty()) {
            throw ImgVaultException(
                "Suno license response carried no key/iv to unwrap.",
            )
        }
        val ctrKey = unwrapSunoLicenseBlob(keyBlob, material, target.songId)
        val ctrIv = unwrapSunoLicenseBlob(ivBlob, material, target.songId)
        Log.w(
            tag,
            "link extraction: [suno-encrypted] license unwrapped for " +
                "${target.songId} — 3rd method in use",
        )
        return withContext(Dispatchers.IO) {
            onProgress("[suno-encrypted] downloading + decrypting the stream (3rd method)")
            val request = Request.Builder().url(target.mediaUrl)
                .header("User-Agent", LinkMediaExtractor.DESKTOP_UA)
                .get()
                .build()
            val part = File(dest.parentFile, dest.name + ".part")
            try {
                http.newBuilder()
                    .callTimeout(120, TimeUnit.SECONDS)
                    .build()
                    .newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw ImgVaultException(
                                "Suno media CDN returned HTTP ${response.code}",
                            )
                        }
                        val body = response.body ?: throw ImgVaultException(
                            "Suno media CDN returned no body.",
                        )
                        body.byteStream().use { input ->
                            FileOutputStream(part).use { output ->
                                decryptSunoCtrStream(input, output, ctrKey, ctrIv) { read ->
                                    onProgress(
                                        "[suno-encrypted] decrypted " +
                                            "${formatBytesForError(read)} (3rd method)",
                                    )
                                }
                            }
                        }
                    }
                dest.parentFile?.mkdirs()
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                dest
            } catch (error: Exception) {
                part.delete()
                throw error
            }
        }
    }

    private suspend fun requestJson(
        url: String,
        token: String,
        timeoutMs: Long,
        postJson: String? = null,
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", LinkMediaExtractor.DESKTOP_UA)
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        if (postJson != null) {
            builder.post(postJson.toRequestBody("application/json".toMediaType()))
        } else {
            builder.get()
        }
        http.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
            .newCall(builder.build()).execute().use { response ->
                response.code to response.body?.string().orEmpty()
            }
    }

    private fun parseJsonObject(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body).asJsonObjectOrEmpty() }
            .getOrNull()

    private fun errorDetail(body: String): String {
        val root = parseJsonObject(body)
        if (root != null && root.isNotEmpty()) {
            return listOf("detail", "message", "reason")
                .firstNotNullOfOrNull { key ->
                    root[key].asTextOrEmpty().trim().takeIf { it.isNotEmpty() }
                }.orEmpty()
        }
        return body.trim().take(160)
    }

    /** InputStream.readNBytes is API 33+; minSdk is 26 */
    private fun InputStream.readNBytesCompat(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = read(buffer, read, count - read)
            if (n < 0) break
            read += n
        }
        return buffer.copyOf(read)
    }
}
