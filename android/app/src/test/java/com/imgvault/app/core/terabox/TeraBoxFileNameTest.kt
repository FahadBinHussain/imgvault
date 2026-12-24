package com.imgvault.app.core.terabox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TeraBox destination-name sanitizer (1.0.96): Facebook share
 * names (long title + emoji + fullwidth ｜ + .mkv) all died at
 * precreate with errno -7 while short Instagram names uploaded.
 * Port of the extension's sanitizeTeraBoxFileName.
 */
class TeraBoxFileNameTest {

    @Test
    fun facebookLongEmojiNameIsCappedAndCleaned() {
        val fb = "33K views · 905 reactions ｜ Would you take the long way home " +
            "if the sunset looked like this? 🌅🚗 A quiet coastal d " +
            "[1715293040043275].mkv"
        val safe = sanitizeTeraBoxFileName(fb)
        assertTrue("length ${safe.length} over cap: $safe", safe.length <= 120)
        assertTrue(safe.endsWith(".mkv"))
        assertFalse(safe.contains("｜"))
        assertFalse(safe.contains("🌅"))
        assertFalse(safe.contains("?"))
        assertTrue(safe.startsWith("33K views"))
    }

    @Test
    fun instagramShortNamePassesThrough() {
        assertEquals(
            "Video by james.miley3 [DhJcqWcoT].mp4",
            sanitizeTeraBoxFileName("Video by james.miley3 [DhJcqWcoT].mp4"),
        )
        assertEquals("Instagram.png", sanitizeTeraBoxFileName("Instagram.png"))
    }

    @Test
    fun fullwidthAndForbiddenCharsAreMapped() {
        assertEquals(
            "a_b_c_d_e.mp4",
            sanitizeTeraBoxFileName("a｜b：c／d*e.mp4"),
        )
        assertEquals(
            "title.mp4",
            sanitizeTeraBoxFileName("（title）.mp4"),
        )
    }

    @Test
    fun longNameWithoutExtensionIsCapped() {
        val safe = sanitizeTeraBoxFileName("x".repeat(200))
        assertEquals(120, safe.length)
    }

    @Test
    fun emojiOnlyNameKeepsExtension() {
        assertEquals("upload.mkv", sanitizeTeraBoxFileName("🌅🚗.mkv"))
        assertEquals("upload", sanitizeTeraBoxFileName(""))
        assertEquals("upload", sanitizeTeraBoxFileName("🌅"))
    }

    @Test
    fun pathIsStrippedAndQuestionMarkBecomesUnderscore() {
        assertEquals(
            "video.mp4",
            sanitizeTeraBoxFileName("/some/dir/video.mp4"),
        )
        // "?" in a title is not a query delimiter — extension survives
        assertEquals(
            "looked like this_.mkv",
            sanitizeTeraBoxFileName("looked like this?.mkv"),
        )
    }

    @Test
    fun nameRejectedErrnoIsNamed() {
        assertTrue(teraBoxWriteError("precreate", -7, "invalid name").contains("errno -7"))
        assertEquals(
            TeraBoxWriteRetry.NONE,
            teraBoxWriteRetry(true, -7, "invalid name"),
        )
    }
}
