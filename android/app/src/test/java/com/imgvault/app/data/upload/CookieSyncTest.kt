package com.imgvault.app.data.upload

import java.io.File
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pins cookie sync (1.0.49). Everything here is pure — no Android, no
 * network — so it runs in the JVM unit tests. The decrypt path is pinned
 * by the FIXED test vector from the spec (fixed key + nonce + blob), and
 * the encrypt path is only used inside the tests to build blobs that
 * must be rejected. yt-dlp execution itself cannot run in a JVM test;
 * the phone covers it.
 */
class CookieSyncTest {

    companion object {
        // The FIXED test vector — copied character-for-character from the
        // spec. Do not change these values: the extension side is built
        // against exactly this blob.
        const val KEY_HEX =
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        const val KEY_B64URL = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        const val NONCE_B64 = "ICEiIyQlJicoKSor"
        const val PLAINTEXT =
            "{\"v\":1,\"pushedAt\":\"2026-12-04T00:00:00.000Z\",\"cookies\":" +
                "[{\"name\":\"sessionid\",\"value\":\"abc123\",\"domain\":\".instagram.com\"," +
                "\"path\":\"/\",\"secure\":true,\"hostOnly\":false,\"expirationDate\":0}]}"
        const val CIPHERTEXT_B64 =
            "qRjQUlapNixqCTGmpHy1jfJzzq63slXDXcRBIn3ebjlPvtU+vhUb6iTNNLB0K3ynjUGF6+keFzq1QBF8Idco5/pVqHjl/or44g7LC5krWA2g8hE+lZrkff598Qg2PvqzbzVHOOp+vN2g8tdzwpG/ch2/7C38/IMvIJNzZ9e9oAceyF/tXo12wwCtmB58SnmK9aJERqfXtOZJKodJ67+iqPXXWVesmgXtld6m0uJLb86JiYz5FL7TMUQ57Roy/eOLRrLAeKhE"
        const val BLOB =
            "eyJ2IjoxLCJub25jZSI6IklDRWlJeVFsSmljb0tTb3IiLCJjaXBoZXJ0ZXh0IjoicVJqUVVsYXBOaXhxQ1RHbXBIeTFqZkp6enE2M3NsWERYY1JCSW4zZWJqbFB2dFUrdmhVYjZpVE5OTEIwSzN5bmpVR0Y2K2tlRnpxMVFCRjhJZGNvNS9wVnFIamwvb3I0NGc3TEM1a3JXQTJnOGhFK2xacmtmZjU5OFFnMlB2cXpielZIT09wK3ZOMmc4dGR6d3BHL2NoMi83QzM4L0lNdklKTnpaOWU5b0FjZXlGL3RYbzEyd3dDdG1CNThTbm1LOWFKRVJxZlh0T1pKS29kSjY3K2lxUFhYV1Zlc21nWHRsZDZtMHVKTGI4NkppWXo1Rkw3VE1VUTU3Um95L2VPTFJyTEFlS2hFIn0="

        /** the test vector's push time + 1h — the sync is fresh there */
        val FIXED_NOW: Instant = Instant.parse("2026-12-04T01:00:00Z")
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    /** Build a mailbox blob for an arbitrary plaintext (test-side encrypt only). */
    private fun encryptBlob(plaintext: String, keyBytes: ByteArray, nonceBytes: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonceBytes))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val outer = "{\"v\":1,\"nonce\":\"${Base64.getEncoder().encodeToString(nonceBytes)}\"," +
            "\"ciphertext\":\"${Base64.getEncoder().encodeToString(ciphertext)}\"}"
        return Base64.getEncoder().encodeToString(outer.toByteArray(Charsets.UTF_8))
    }

    private fun blobWithOuter(version: Int, nonceB64: String, ciphertextB64: String): String {
        val outer = "{\"v\":$version,\"nonce\":\"$nonceB64\",\"ciphertext\":\"$ciphertextB64\"}"
        return Base64.getEncoder().encodeToString(outer.toByteArray(Charsets.UTF_8))
    }

    // --- the fixed test vector ---

    @Test
    fun `test vector blob decrypts to the plaintext exactly`() {
        val keyBytes = hexToBytes(KEY_HEX)
        assertEquals(PLAINTEXT, decryptCookieBlobToPlaintext(BLOB, keyBytes))
    }

    @Test
    fun `test vector parses to the cookie and the push time`() {
        val payload = decryptCookieBlob(BLOB, hexToBytes(KEY_HEX))
        assertEquals(Instant.parse("2026-12-04T00:00:00.000Z"), payload.pushedAt)
        assertEquals(
            listOf(
                BrowserCookie(
                    domain = ".instagram.com",
                    hostOnly = false,
                    path = "/",
                    secure = true,
                    expirationDate = 0,
                    name = "sessionid",
                    value = "abc123",
                ),
            ),
            payload.cookies,
        )
    }

    @Test
    fun `test vector ciphertext is the aes-gcm output for the fixed key and nonce`() {
        // The blob's own fields must be the spec's nonce + ciphertext —
        // if the blob were re-wrapped with a different nonce this fails.
        val outer = String(Base64.getDecoder().decode(BLOB), Charsets.UTF_8)
        assertTrue(outer.contains("\"nonce\":\"$NONCE_B64\""))
        assertTrue(outer.contains("\"ciphertext\":\"$CIPHERTEXT_B64\""))
    }

    // --- decrypt failures are loud, never silent-empty ---

    @Test
    fun `wrong key throws cookie sync exception`() {
        val wrongKey = ByteArray(32) { 0xFF.toByte() }
        try {
            decryptCookieBlob(BLOB, wrongKey)
            fail("expected CookieSyncException")
        } catch (e: CookieSyncException) {
            assertTrue(e.message!!.contains("could not be decrypted"))
        }
    }

    @Test
    fun `corrupt ciphertext throws cookie sync exception`() {
        val bytes = Base64.getDecoder().decode(CIPHERTEXT_B64)
        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
        val blob = blobWithOuter(1, NONCE_B64, Base64.getEncoder().encodeToString(bytes))
        try {
            decryptCookieBlob(blob, hexToBytes(KEY_HEX))
            fail("expected CookieSyncException")
        } catch (e: CookieSyncException) {
            assertTrue(e.message!!.contains("could not be decrypted"))
        }
    }

    @Test
    fun `outer version other than 1 is rejected`() {
        val blob = blobWithOuter(2, NONCE_B64, CIPHERTEXT_B64)
        try {
            decryptCookieBlobToPlaintext(blob, hexToBytes(KEY_HEX))
            fail("expected CookieSyncException")
        } catch (e: CookieSyncException) {
            assertTrue(e.message!!.contains("version 2"))
        }
    }

    @Test
    fun `plaintext version other than 1 is rejected`() {
        val plaintext =
            "{\"v\":2,\"pushedAt\":\"2026-12-04T00:00:00.000Z\",\"cookies\":[]}"
        val blob = encryptBlob(
            plaintext,
            hexToBytes(KEY_HEX),
            Base64.getDecoder().decode(NONCE_B64),
        )
        try {
            decryptCookieBlob(blob, hexToBytes(KEY_HEX))
            fail("expected CookieSyncException")
        } catch (e: CookieSyncException) {
            assertTrue(e.message!!.contains("version 2"))
        }
    }

    @Test
    fun `blob that is not base64 throws cookie sync exception`() {
        try {
            decryptCookieBlob("!!!not base64!!!", hexToBytes(KEY_HEX))
            fail("expected CookieSyncException")
        } catch (e: CookieSyncException) {
            assertTrue(e.message!!.contains("not valid base64"))
        }
    }

    // --- the sync key ---

    @Test
    fun `key parses from base64url to the 32 spec bytes`() {
        assertEquals(hexToBytes(KEY_HEX).toList(), parseSyncKey(KEY_B64URL).toList())
    }

    @Test
    fun `short key is rejected`() {
        // 16 bytes, not 32.
        try {
            parseSyncKey("AAECAwQFBgcICQoLDA0ODxA")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("exactly 32 bytes"))
        }
    }

    @Test
    fun `bad base64url is rejected`() {
        try {
            parseSyncKey("!!!not-a-key!!!")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not valid base64url"))
        }
    }

    @Test
    fun `standard base64 characters are rejected`() {
        // '+' is not in the base64url alphabet.
        try {
            parseSyncKey("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8+")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not valid base64url"))
        }
    }

    @Test
    fun `empty key is rejected`() {
        try {
            parseSyncKey("   ")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("empty"))
        }
    }

    // --- staleness at the 48h boundary ---

    @Test
    fun `47h59m is fresh and 48h01m is stale`() {
        val pushedAt = Instant.parse("2026-12-04T12:00:00Z")
        assertFalse(isStale(pushedAt, Instant.parse("2026-12-06T11:59:00Z")))
        assertTrue(isStale(pushedAt, Instant.parse("2026-12-06T12:01:00Z")))
    }

    @Test
    fun `exactly 48h is still fresh`() {
        val pushedAt = Instant.parse("2026-12-04T12:00:00Z")
        assertFalse(isStale(pushedAt, Instant.parse("2026-12-06T12:00:00Z")))
    }

    // --- fetch: quiet nulls vs loud throws ---

    @Test
    fun `no key set returns null without reading the mailbox`() = runTest {
        val sync = CookieSync(
            readSyncKeyB64Url = { null },
            readMailboxBlob = { error("the mailbox must not be read without a key") },
            now = { FIXED_NOW },
        )
        assertNull(sync.fetchSyncedCookies())
    }

    @Test
    fun `blank key reads as no key`() = runTest {
        val sync = CookieSync(
            readSyncKeyB64Url = { "   " },
            readMailboxBlob = { error("the mailbox must not be read without a key") },
            now = { FIXED_NOW },
        )
        assertNull(sync.fetchSyncedCookies())
    }

    @Test
    fun `no mailbox row returns null`() = runTest {
        val sync = CookieSync(
            readSyncKeyB64Url = { KEY_B64URL },
            readMailboxBlob = { null },
            now = { FIXED_NOW },
        )
        assertNull(sync.fetchSyncedCookies())
    }

    @Test
    fun `fetch returns the decrypted set fresh`() = runTest {
        val sync = CookieSync(
            readSyncKeyB64Url = { KEY_B64URL },
            readMailboxBlob = { BLOB },
            now = { FIXED_NOW },
        )
        val synced = sync.fetchSyncedCookies()
        assertNotNull(synced)
        assertEquals(Instant.parse("2026-12-04T00:00:00.000Z"), synced!!.pushedAt)
        assertFalse(synced.stale)
        assertEquals(1, synced.cookies.size)
        assertEquals("sessionid", synced.cookies[0].name)
    }

    @Test
    fun `fetch with a wrong key throws loudly`() = runTest {
        val wrongKey = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32) { 0xFF.toByte() })
        val sync = CookieSync(
            readSyncKeyB64Url = { wrongKey },
            readMailboxBlob = { BLOB },
            now = { FIXED_NOW },
        )
        try {
            sync.fetchSyncedCookies()
            fail("expected CookieSyncException")
        } catch (e: CookieSyncException) {
            assertTrue(e.message!!.contains("could not be decrypted"))
        }
    }

    @Test
    fun `memory cache holds until force refresh`() = runTest {
        var blob: String? = BLOB
        val sync = CookieSync(
            readSyncKeyB64Url = { KEY_B64URL },
            readMailboxBlob = { blob },
            now = { FIXED_NOW },
        )
        val first = sync.fetchSyncedCookies()
        assertNotNull(first)
        blob = null
        // No force: the cached set comes back even though the row is gone.
        assertEquals(first, sync.fetchSyncedCookies())
        // Force: Neon is re-read and the missing row reads as null.
        assertNull(sync.fetchSyncedCookies(forceRefresh = true))
    }

    // --- the decrypted cookie lands in the Netscape file intact ---

    @Test
    fun `decrypted cookie maps to the netscape file unchanged`() {
        val payload = decryptCookieBlob(BLOB, hexToBytes(KEY_HEX))
        val dir = File.createTempFile("cookies", "").parentFile!!
        val file = writeNetscapeCookiesFile(payload.cookies, dir)
        try {
            val text = file!!.readText()
            // hostOnly=false -> TRUE subdomain flag; session expiry 0.
            assertTrue(text.contains(".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tabc123\n"))
        } finally {
            file?.delete()
        }
    }

    // --- domain filtering ---

    @Test
    fun `synced cookies filter to the target domain`() {
        val cookies = listOf(
            BrowserCookie(".instagram.com", hostOnly = false, path = "/", secure = true, expirationDate = 0, name = "sessionid", value = "abc123"),
            BrowserCookie("www.instagram.com", hostOnly = true, path = "/", secure = true, expirationDate = 0, name = "ds_user_id", value = "42"),
            BrowserCookie(".facebook.com", hostOnly = false, path = "/", secure = true, expirationDate = 0, name = "c_user", value = "100"),
        )
        // A dot-domain covers subdomains; a host-only cookie needs the exact host.
        assertEquals(
            listOf("sessionid", "ds_user_id"),
            syncedCookiesForUrl(cookies, "https://www.instagram.com/reel/123").map { it.name },
        )
        assertEquals(
            listOf("sessionid"),
            syncedCookiesForUrl(cookies, "https://instagram.com/reel/123").map { it.name },
        )
        assertEquals(
            listOf("c_user"),
            syncedCookiesForUrl(cookies, "https://www.facebook.com/reel/123").map { it.name },
        )
        assertEquals(
            emptyList<String>(),
            syncedCookiesForUrl(cookies, "https://www.youtube.com/watch?v=abc").map { it.name },
        )
    }

    @Test
    fun `first cookie per name wins`() {
        val cookies = listOf(
            BrowserCookie(".instagram.com", hostOnly = false, path = "/", secure = true, expirationDate = 0, name = "sessionid", value = "abc123"),
            BrowserCookie("www.instagram.com", hostOnly = true, path = "/", secure = true, expirationDate = 0, name = "sessionid", value = "stale"),
        )
        val filtered = syncedCookiesForUrl(cookies, "https://www.instagram.com/reel/123")
        assertEquals(1, filtered.size)
        assertEquals("abc123", filtered[0].value)
    }

    // --- the restricted-failure trigger for the force-refresh retry ---

    @Test
    fun `restricted failures are the login wall cases`() {
        assertTrue(isRestrictedFailure("ERROR: This video is only available to logged-in users. Please log in for access."))
        assertTrue(isRestrictedFailure("ERROR: raise_login_required: login required"))
        assertTrue(isRestrictedFailure("ERROR: sign in to confirm your age"))
        assertTrue(isRestrictedFailure("ERROR: sign in to confirm you're not a bot"))
        assertTrue(isRestrictedFailure("ERROR: sign in to confirm you’re not a bot"))
    }

    @Test
    fun `plain 403 and unavailable are not restricted failures`() {
        assertFalse(isRestrictedFailure("ERROR: HTTP Error 403: Forbidden"))
        assertFalse(isRestrictedFailure("ERROR: Video unavailable"))
        assertFalse(isRestrictedFailure(""))
    }
}
