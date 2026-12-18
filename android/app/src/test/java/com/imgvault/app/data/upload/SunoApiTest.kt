package com.imgvault.app.data.upload

import com.imgvault.app.data.ImgVaultException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Parity #9: Suno resolve tiers + encrypted-clip decrypt, pinned pure. */
class SunoApiTest {

    private val songId = "11111111-2222-3333-4444-555555555555"

    @Test
    fun `song id extraction covers every extension pattern`() {
        assertEquals(songId, extractSunoSongId("https://suno.com/song/$songId"))
        assertEquals(songId, extractSunoSongId("https://suno.ai/s/$songId"))
        assertEquals(songId, extractSunoSongId("https://www.suno.com/embed/$songId"))
        assertEquals(songId, extractSunoSongId("https://suno.com/clip/$songId?x=1"))
        assertEquals(songId, extractSunoSongId("https://suno.com/?clipId=$songId"))
        assertEquals(songId, extractSunoSongId("https://suno.com/create?id=$songId"))
        assertEquals(songId, extractSunoSongId("https://cdn.suno.com/$songId.mp4"))
        assertEquals(songId, extractSunoSongId("https://suno.com/$songId.m4a"))
        assertEquals(songId, extractSunoSongId("https://sunoai.ai/track/$songId"))
        assertEquals(
            songId.lowercase(),
            extractSunoSongId("https://suno.com/song/${songId.uppercase()}"),
        )
    }

    @Test
    fun `non suno urls never yield a song id`() {
        assertNull(extractSunoSongId("https://www.youtube.com/watch?v=$songId"))
        assertNull(extractSunoSongId("https://suno.com/playlist/abc"))
        assertNull(extractSunoSongId("not a url"))
        assertFalse(isSunoUrl("https://example.com/song/$songId"))
        assertTrue(isSunoUrl("https://suno.com/song/$songId"))
    }

    @Test
    fun `page title is title dash artist with honest fallbacks`() {
        assertEquals(
            "Midnight Run - Fahad",
            buildSunoPageTitle("Midnight Run", "Fahad", "fahad_h", songId),
        )
        assertEquals(
            "Midnight Run - fahad_h",
            buildSunoPageTitle("Midnight Run", "", "fahad_h", songId),
        )
        assertEquals("Midnight Run", buildSunoPageTitle("Midnight Run", "", "", songId))
        assertEquals("Suno [$songId]", buildSunoPageTitle("", "", "", songId))
    }

    @Test
    fun `clip parsing reads title thumb and media entries`() {
        val root = Json.parseToJsonElement(
            """{"title":"Song","display_name":"Artist",
               "image_large_url":"https://cdn.example.com/big.jpg",
               "image_url":"https://cdn.example.com/small.jpg",
               "video_url":"https://cdn.example.com/v.mp4",
               "audio_url":"https://studio-api-prod.suno.com/api/forbidden",
               "media_urls":[{"url":"https://cdn.example.com/enc",
                              "encoding":"1.0.0","content_type":"audio/mp4"}]}""",
        ).jsonObject
        val clip = parseSunoClip(root, songId)
        assertEquals("Song - Artist", clip.pageTitle)
        assertEquals("https://cdn.example.com/big.jpg", clip.thumbnailUrl)
        assertEquals("https://cdn.example.com/v.mp4", clip.videoUrl)
        assertEquals(1, clip.mediaEntries.size)
        assertEquals("1.0.0", clip.mediaEntries.single().encoding)
    }

    private fun clip(
        videoUrl: String = "",
        audioUrl: String = "",
        entries: List<SunoMediaEntry> = emptyList(),
    ) = SunoClip(
        songId = songId,
        pageTitle = "Song - Artist",
        videoUrl = videoUrl,
        audioUrl = audioUrl,
        mediaEntries = entries,
    )

    @Test
    fun `usable video url wins first`() = runBlocking {
        val target = resolveSunoTarget(
            clip(videoUrl = "https://cdn.example.com/v.mp4"),
            hasToken = false,
        )
        assertTrue(target is SunoResolveTarget.Direct)
        assertEquals("video_url", target.sourceKind)
        assertEquals("Song - Artist [$songId].mp4", target.fileName)
    }

    @Test
    fun `official download polls processing then ready`() = runBlocking {
        var attempts = 0
        val target = resolveSunoTarget(
            clip(),
            hasToken = true,
            pollIntervalMs = 1,
            downloadAttempt = {
                attempts++
                if (attempts < 3) {
                    SunoDownloadPoll.Processing
                } else {
                    SunoDownloadPoll.Ready("https://cdn.example.com/official.mp4")
                }
            },
            sleep = {},
        )
        assertEquals(3, attempts)
        assertEquals("official_download", target.sourceKind)
    }

    @Test
    fun `official refusal falls through to the encrypted tier`() = runBlocking {
        val target = resolveSunoTarget(
            clip(
                entries = listOf(
                    SunoMediaEntry("https://cdn.example.com/enc", "1.0.0", "audio/mp4"),
                ),
            ),
            hasToken = true,
            downloadAttempt = { SunoDownloadPoll.Refused("HTTP 403: not allowed") },
            sleep = {},
        )
        assertTrue(target is SunoResolveTarget.Encrypted)
        assertEquals("encrypted_media", target.sourceKind)
        assertTrue(target.fileName.endsWith(".m4a"))
    }

    @Test
    fun `plain audio url is never a downloadable target`() = runBlocking {
        try {
            resolveSunoTarget(
                clip(audioUrl = "https://cdn.example.com/plain.mp3"),
                hasToken = false,
            )
            fail("expected a loud failure")
        } catch (error: ImgVaultException) {
            assertTrue(error.message.orEmpty().contains("audio_url exists"))
            assertTrue(error.message.orEmpty().contains("no Suno __session cookie"))
        }
    }

    @Test
    fun `failure enumerates every tier`() {
        val reasons = sunoFailureReasons(
            clip(
                audioUrl = "https://studio-api-prod.suno.com/api/forbidden",
                entries = listOf(SunoMediaEntry("https://x", "2.0.0")),
            ),
            downloadRefusal = "HTTP 401 (expired)",
            hasToken = true,
        )
        assertTrue(reasons.any { it.contains("video_url is empty") })
        assertTrue(reasons.any { it.contains("audio_url is forbidden") })
        assertTrue(reasons.any { it.contains("encoding 2.0.0") })
        assertTrue(reasons.any { it.contains("official MP4 download endpoint refused") })
    }

    @Test
    fun `session token picks the suno cookie`() {
        val cookies = listOf(
            BrowserCookie("example.com", true, "/", true, 0, "__session", "wrong"),
            BrowserCookie(".suno.com", false, "/", true, 0, "__session", "right"),
            BrowserCookie(".suno.com", false, "/", true, 0, "other", "x"),
        )
        assertEquals("right", pickSunoSessionToken(cookies))
        assertEquals("", pickSunoSessionToken(emptyList()))
    }

    // --- crypto fixture: build the license blobs the way Suno does ---

    private fun wrapLicenseBlob(plain: ByteArray, material: String, id: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        val iv = ByteArray(12) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(digest, "AES"),
            GCMParameterSpec(128, iv),
        )
        cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + cipher.doFinal(plain))
    }

    private fun ctrEncrypt(plain: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }

    @Test
    fun `license unwrap and ctr decrypt round trip to an m4a`() {
        val material = "guest-token-value"
        val ctrKey = ByteArray(16) { (it * 7 + 3).toByte() }
        // counter carry: iv ends in 0xff, plaintext spans 3 blocks
        val ctrIv = ByteArray(16) { if (it == 15) 0xff.toByte() else it.toByte() }
        val plain = ByteArray(48) { it.toByte() }
        // ftyp box at offset 4
        "ftyp".toByteArray().copyInto(plain, 4)

        val unwrappedKey = unwrapSunoLicenseBlob(
            wrapLicenseBlob(ctrKey, material, songId), material, songId,
        )
        val unwrappedIv = unwrapSunoLicenseBlob(
            wrapLicenseBlob(ctrIv, material, songId), material, songId,
        )
        assertArrayEquals(ctrKey, unwrappedKey)
        assertArrayEquals(ctrIv, unwrappedIv)

        val decrypted = decryptSunoCtrBytes(
            ctrEncrypt(plain, ctrKey, ctrIv), unwrappedKey, unwrappedIv,
        )
        assertArrayEquals(plain, decrypted)
        assertTrue(sunoPlaintextHasFtyp(decrypted))
    }

    @Test
    fun `wrong material or aad fails the unwrap loudly`() {
        val blob = wrapLicenseBlob(ByteArray(16), "right-material", songId)
        try {
            unwrapSunoLicenseBlob(blob, "wrong-material", songId)
            fail("expected unwrap failure")
        } catch (error: ImgVaultException) {
            assertTrue(error.message.orEmpty().contains("unwrap failed"))
        }
        try {
            unwrapSunoLicenseBlob(blob, "right-material", "other-song-id")
            fail("expected unwrap failure")
        } catch (error: ImgVaultException) {
            assertTrue(error.message.orEmpty().contains("unwrap failed"))
        }
    }

    @Test
    fun `non ftyp plaintext is refused`() {
        val key = ByteArray(16) { 1 }
        val iv = ByteArray(16) { 2 }
        val plain = ByteArray(32) { 9 }
        try {
            decryptSunoCtrBytes(ctrEncrypt(plain, key, iv), key, iv)
            fail("expected ftyp refusal")
        } catch (error: ImgVaultException) {
            assertTrue(error.message.orEmpty().contains("ftyp"))
        }
        assertFalse(sunoPlaintextHasFtyp(plain))
    }
}
