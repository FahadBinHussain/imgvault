package com.imgvault.app.data.upload

import com.imgvault.app.core.neon.NeonClient
import com.imgvault.app.core.neon.asTextOrEmpty
import com.imgvault.app.core.settings.SettingsRepository
import com.imgvault.app.data.ImgVaultException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient

/** The mailbox row exists but cannot be read — wrong key, corrupt blob, unknown version. Loud on purpose. */
class CookieSyncException(message: String, cause: Throwable? = null) : ImgVaultException(message, cause)

/** The decrypted mailbox row: the extension's cookies plus when it pushed them. */
data class SyncedCookies(
    val cookies: List<BrowserCookie>,
    val pushedAt: Instant,
    val stale: Boolean,
)

/** The decrypted payload before the staleness check — what the tests pin. */
data class SyncedCookiePayload(
    val cookies: List<BrowserCookie>,
    val pushedAt: Instant,
)

/**
 * Cookie sync (1.0.49) — the Android side of the extension → phone cookie
 * handoff, so restricted Instagram / Facebook reels download without
 * logging in on the phone.
 *
 * The desktop extension encrypts the user's real browser session cookies
 * into ONE opaque blob (AES-GCM, see [decryptCookieBlob]) and writes it to
 * a single mailbox row in the user's own Neon database. This side reads
 * that row, decrypts it with the sync key (32 random bytes, base64url,
 * stored ONLY in [com.imgvault.app.core.security.SecureStore]), and hands
 * the cookies to yt-dlp as a Netscape file — the same file the WebView
 * cookies already go through.
 *
 * Nothing secret is ever logged: not the key, not a cookie value, not the
 * Neon connection string. A blob that EXISTS but cannot be decrypted is a
 * real error and throws [CookieSyncException] — it must never silently
 * become "no cookies", or a wrong key would look exactly like "no sync".
 * The quiet cases are the ones where there is nothing to read at all: no
 * key set, no mailbox row, or Neon unconfigured — those return null and
 * the caller falls back to the WebView cookies.
 *
 * The pure pieces ([parseSyncKey], [decryptCookieBlob],
 * [syncedCookiesForUrl], [isStale]) take no Android and no network, so
 * the JVM unit tests pin them — including the fixed test vector.
 */
class CookieSync(
    private val readSyncKeyB64Url: () -> String?,
    private val readMailboxBlob: suspend () -> String?,
    private val now: () -> Instant = { Instant.now() },
) {
    @Volatile
    private var cached: SyncedCookies? = null

    @Volatile
    private var cachedAt: Instant? = null

    /**
     * The synced cookies, or null when there is nothing to read (no key,
     * no row, Neon unconfigured). Throws [CookieSyncException] when a blob
     * EXISTS but cannot be decrypted. The decrypted set is cached in
     * memory for [CACHE_TTL_MINUTES] minutes; [forceRefresh] always
     * re-reads Neon — the restricted-failure retry path uses it.
     */
    suspend fun fetchSyncedCookies(forceRefresh: Boolean = false): SyncedCookies? =
        withContext(Dispatchers.IO) {
            val nowNow = now()
            if (!forceRefresh) {
                val held = cached
                val heldAt = cachedAt
                if (held != null && heldAt != null &&
                    Duration.between(heldAt, nowNow).toMinutes() < CACHE_TTL_MINUTES
                ) {
                    return@withContext held
                }
            }
            val keyB64 = readSyncKeyB64Url()?.trim().orEmpty()
            if (keyB64.isEmpty()) return@withContext null
            val keyBytes = try {
                parseSyncKey(keyB64)
            } catch (e: IllegalArgumentException) {
                throw CookieSyncException(
                    "The stored cookie sync key is not a valid 32-byte base64url key — " +
                        "paste or scan it again in Settings.",
                    e,
                )
            }
            val blob = readMailboxBlob() ?: return@withContext null
            if (blob.isBlank()) return@withContext null
            val payload = decryptCookieBlob(blob, keyBytes)
            val result = SyncedCookies(payload.cookies, payload.pushedAt, isStale(payload.pushedAt, nowNow))
            cached = result
            cachedAt = nowNow
            result
        }

    companion object {
        /** the mailbox: one row, id 'default' — the extension writes it, this reads it */
        const val MAILBOX_SQL =
            "select blob, updated_at from imgvault_cookie_sync where id = 'default'"

        /** a sync older than this is usable but warned about, loudly */
        const val STALE_AFTER_HOURS = 48L

        /** the in-memory cache lifetime — a few minutes, never a day */
        const val CACHE_TTL_MINUTES = 5L

        /** the stale note, appended to the failure message the user sees */
        const val STALE_NOTE =
            "Synced cookies are over 48h old — push a fresh sync from the extension."

        /**
         * The production wiring: the key from the Keystore-backed store,
         * the blob from Neon over the user's own connection string. Null
         * when Neon is unconfigured — a Neon failure itself throws, never
         * reads as "no sync".
         */
        fun fromSettings(settings: SettingsRepository, http: OkHttpClient): CookieSync {
            return CookieSync(
                readSyncKeyB64Url = { settings.cookieSyncKey },
                readMailboxBlob = {
                    val connectionString = settings.neonUrl?.trim().orEmpty()
                    if (connectionString.isEmpty()) {
                        null
                    } else {
                        val rows = NeonClient(connectionString, http).query(MAILBOX_SQL)
                        rows.firstOrNull()?.get("blob")?.asTextOrEmpty()
                            ?.takeIf { it.isNotBlank() }
                    }
                },
            )
        }
    }
}

/**
 * The sync key, base64url with no padding (what the extension shows):
 * exactly 32 bytes after decoding. Anything else is rejected with a
 * clear reason — a wrong-length key must never reach the decryptor and
 * come back as a cryptic AEAD failure.
 */
fun parseSyncKey(base64url: String): ByteArray {
    val clean = base64url.trim()
    if (clean.isEmpty()) {
        throw IllegalArgumentException(
            "The sync key is empty — paste the key from the extension or scan its QR code.",
        )
    }
    val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
    val bytes = try {
        Base64.getUrlDecoder().decode(padded)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException(
            "The sync key is not valid base64url — paste the key exactly as the extension shows it.",
            e,
        )
    }
    if (bytes.size != 32) {
        throw IllegalArgumentException(
            "The sync key must decode to exactly 32 bytes, but it decoded to ${bytes.size} — " +
                "paste the key exactly as the extension shows it.",
        )
    }
    return bytes
}

/**
 * Decrypt the mailbox blob to its plaintext JSON string.
 *
 * Blob format (exact, shared with the extension — do not redesign it):
 * base64( UTF-8 JSON `{"v":1,"nonce": base64(nonce),
 * "ciphertext": base64(ciphertext)}` ). AES-GCM 256-bit, 12-byte nonce,
 * ciphertext = ciphertext || 16-byte tag (the WebCrypto layout, which
 * Java's AES/GCM/NoPadding expects as-is). A version other than 1 — outer
 * or inner — is rejected loudly: an old app reading a new format would
 * silently misread the cookies.
 */
fun decryptCookieBlobToPlaintext(blob: String, keyBytes: ByteArray): String {
    val outerBytes = try {
        Base64.getDecoder().decode(blob.trim())
    } catch (e: IllegalArgumentException) {
        throw CookieSyncException(
            "The synced cookie blob is not valid base64 — the mailbox row is corrupt. " +
                "Push a fresh sync from the extension.",
            e,
        )
    }
    val outer = try {
        Json.parseToJsonElement(String(outerBytes, Charsets.UTF_8)).jsonObject
    } catch (e: Exception) {
        throw CookieSyncException(
            "The synced cookie blob is not valid JSON — the mailbox row is corrupt. " +
                "Push a fresh sync from the extension.",
            e,
        )
    }
    val version = outer["v"]?.jsonPrimitive?.intOrNull
    if (version != 1) {
        throw CookieSyncException(
            "The synced cookie blob has version ${version ?: "?"}, but this app only reads " +
                "version 1 — update the app or push a fresh sync from the extension.",
        )
    }
    val nonce = try {
        Base64.getDecoder().decode(outer["nonce"]?.jsonPrimitive?.contentOrNull.orEmpty())
    } catch (e: IllegalArgumentException) {
        throw CookieSyncException("The synced cookie blob has an unreadable nonce.", e)
    }
    if (nonce.size != 12) {
        throw CookieSyncException(
            "The synced cookie blob has a ${nonce.size}-byte nonce, but AES-GCM needs 12 — " +
                "the mailbox row is corrupt. Push a fresh sync from the extension.",
        )
    }
    val ciphertext = try {
        Base64.getDecoder().decode(outer["ciphertext"]?.jsonPrimitive?.contentOrNull.orEmpty())
    } catch (e: IllegalArgumentException) {
        throw CookieSyncException("The synced cookie blob has unreadable ciphertext.", e)
    }
    val plainBytes = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, nonce),
        )
        cipher.doFinal(ciphertext)
    } catch (e: Exception) {
        throw CookieSyncException(
            "The synced cookies could not be decrypted with the stored sync key — " +
                "the key is wrong or the blob is corrupt. Paste or scan the key again in Settings.",
            e,
        )
    }
    return String(plainBytes, Charsets.UTF_8)
}

/**
 * Decrypt the mailbox blob into the cookie list + push time.
 *
 * Plaintext format (exact): UTF-8 JSON `{"v":1,"pushedAt":"<ISO-8601>",
 * "cookies":[{"name","value","domain","path","secure","hostOnly",
 * "expirationDate"}]}`. Rows with no name or no domain are dropped —
 * yt-dlp cannot use them and a nameless row must not break the rest.
 */
fun decryptCookieBlob(blob: String, keyBytes: ByteArray): SyncedCookiePayload {
    val plaintext = decryptCookieBlobToPlaintext(blob, keyBytes)
    val root = try {
        Json.parseToJsonElement(plaintext).jsonObject
    } catch (e: Exception) {
        throw CookieSyncException(
            "The decrypted cookie sync payload is not valid JSON — push a fresh sync from the extension.",
            e,
        )
    }
    val version = root["v"]?.jsonPrimitive?.intOrNull
    if (version != 1) {
        throw CookieSyncException(
            "The synced cookie payload has version ${version ?: "?"}, but this app only reads " +
                "version 1 — push a fresh sync from the extension.",
        )
    }
    val pushedAtText = root["pushedAt"]?.jsonPrimitive?.contentOrNull
        ?: throw CookieSyncException(
            "The synced cookie payload has no pushedAt — push a fresh sync from the extension.",
        )
    val pushedAt = try {
        Instant.parse(pushedAtText)
    } catch (e: Exception) {
        throw CookieSyncException(
            "The synced cookie payload has an unreadable pushedAt — push a fresh sync from the extension.",
            e,
        )
    }
    val cookies = root["cookies"]?.jsonArray?.mapNotNull { element ->
        val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val domain = obj["domain"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (name.isEmpty() || domain.isEmpty()) return@mapNotNull null
        BrowserCookie(
            domain = domain,
            hostOnly = obj["hostOnly"]?.jsonPrimitive?.booleanOrNull ?: false,
            path = obj["path"]?.jsonPrimitive?.contentOrNull ?: "/",
            secure = obj["secure"]?.jsonPrimitive?.booleanOrNull ?: false,
            expirationDate = obj["expirationDate"]?.jsonPrimitive?.longOrNull ?: 0L,
            name = name,
            value = obj["value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }.orEmpty()
    return SyncedCookiePayload(cookies, pushedAt)
}

/** True when the push is older than 48h — strictly older; exactly 48h is still fresh. */
fun isStale(pushedAt: Instant, now: Instant = Instant.now()): Boolean =
    Duration.between(pushedAt, now) > Duration.ofHours(CookieSync.STALE_AFTER_HOURS)

/**
 * The synced cookies that apply to a URL: the cookie's domain must cover
 * the URL's host — exact when hostOnly, the host or any parent domain
 * otherwise (`.instagram.com` covers `www.instagram.com`). First cookie
 * per name wins, like the WebView collection in [LinkMediaExtractor].
 */
fun syncedCookiesForUrl(cookies: List<BrowserCookie>, url: String): List<BrowserCookie> {
    val host = hostOf(url).lowercase()
    if (host.isEmpty()) return emptyList()
    val seenNames = mutableSetOf<String>()
    return cookies.filter { cookie ->
        val bare = cookie.domain.lowercase().trimStart('.')
        if (bare.isEmpty()) return@filter false
        val covers = if (cookie.hostOnly) host == bare else host == bare || host.endsWith(".$bare")
        covers && seenNames.add(cookie.name)
    }
}
