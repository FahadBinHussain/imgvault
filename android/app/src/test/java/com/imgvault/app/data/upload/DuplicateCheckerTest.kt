package com.imgvault.app.data.upload

import com.imgvault.app.data.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the duplicate rules ported from the extension (1.0.42):
 * `duplicate-detector.js` for images, `findVideoDuplicateInItems`
 * for videos — same thresholds, same blocking behaviour.
 */
class DuplicateCheckerTest {

    private fun flip(bits: String, count: Int): String {
        val chars = bits.toCharArray()
        for (i in 0 until count) chars[i] = if (chars[i] == '0') '1' else '0'
        return String(chars)
    }

    private val zeros64 = "0".repeat(64)
    private val ones64 = "1".repeat(64)
    private val zeros1024 = "0".repeat(1024)

    private fun item(
        id: String = "1",
        sha256: String = "",
        pHash: String = "",
        aHash: String = "",
        dHash: String = "",
        width: Int? = 100,
        height: Int? = 100,
        fileName: String = "pic.jpg",
        fileSize: Long? = 1000L,
        fileType: String = "image/jpeg",
        isVideo: Boolean = false,
        sourceImageUrl: String = "",
        sourcePageUrl: String = "",
        pageTitle: String = "pic",
        deletedAt: String = "",
    ) = MediaItem(
        id = id,
        pageTitle = pageTitle,
        fileName = fileName,
        fileSize = fileSize,
        fileType = fileType,
        isVideo = isVideo,
        sourceImageUrl = sourceImageUrl,
        sourcePageUrl = sourcePageUrl,
        width = width,
        height = height,
        sha256 = sha256,
        pHash = pHash,
        aHash = aHash,
        dHash = dHash,
        deletedAt = deletedAt,
    )

    private fun newImage(
        sha256: String = "aaa",
        pHash: String = zeros1024,
        aHash: String = zeros64,
        dHash: String = zeros64,
    ) = NewFileMetadata(
        sha256 = sha256,
        pHash = pHash,
        aHash = aHash,
        dHash = dHash,
        width = 100,
        height = 100,
        fileSize = 1000L,
        fileName = "pic.jpg",
        isVideo = false,
    )

    @Test
    fun `own gallery row never duplicate-blocks a retry`() {
        // 1.0.101: an earlier attempt landed the row, then the worker
        // died before DONE — the retry must not block on itself
        // (the video check always excluded its own row)
        val own = item(id = "android-share-q1", sha256 = "deadbeef")
        val result = checkImageDuplicates(
            newImage(sha256 = "deadbeef"),
            listOf(own),
            excludeItemId = "android-share-q1",
        )
        assertFalse(result.isDuplicate)
        // a different row with the same file still blocks
        val other = checkImageDuplicates(
            newImage(sha256 = "deadbeef"),
            listOf(own, item(id = "other", sha256 = "deadbeef")),
            excludeItemId = "android-share-q1",
        )
        assertTrue(other.isDuplicate)
    }

    @Test
    fun `exact sha256 match blocks`() {
        val result = checkImageDuplicates(newImage(sha256 = "deadbeef"), listOf(item(sha256 = "DEADBEEF")))
        assertTrue(result.isDuplicate)
        assertNotNull(result.exactMatch)
        assertTrue(buildDuplicateError(result).startsWith("Duplicate image detected! (1 unique item found)"))
    }

    @Test
    fun `two of three visual hashes block`() {
        // aHash + dHash identical, pHash completely different — 2/3 without
        // pHash is "review" in the extension, still blocking.
        val existing = item(aHash = zeros64, dHash = zeros64, pHash = "1".repeat(1024))
        val result = checkImageDuplicates(newImage(), listOf(existing))
        assertTrue(result.isDuplicate)
        assertEquals("review", result.visualMatch?.visualStrength)
        assertEquals(2, result.visualMatch?.matchCount)
    }

    @Test
    fun `phash plus one more hash is likely`() {
        val existing = item(pHash = flip(zeros1024, 50), aHash = zeros64, dHash = ones64)
        val result = checkImageDuplicates(newImage(), listOf(existing))
        assertTrue(result.isDuplicate)
        assertEquals("likely", result.visualMatch?.visualStrength)
        assertEquals(2, result.visualMatch?.matchCount)
    }

    @Test
    fun `one visual hash is possible but never blocks`() {
        val existing = item(aHash = zeros64, dHash = ones64, pHash = "1".repeat(1024))
        val result = checkImageDuplicates(newImage(), listOf(existing))
        assertFalse(result.isDuplicate)
        assertEquals(1, result.possibleMatches.size)
        assertEquals("possible", result.possibleMatches[0].visualStrength)
    }

    @Test
    fun `two hashes matching but aspect incompatible downgrades to possible`() {
        // pHash close + aHash identical = 2/3, but 16:9 vs 1:1 — aspect
        // diff 0.44 > 0.25 — so the extension records it as a possible
        // match, never a block.
        val existing = item(pHash = flip(zeros1024, 50), aHash = zeros64, dHash = ones64)
        val meta = newImage().copy(width = 1600, height = 900)
        val result = checkImageDuplicates(meta, listOf(existing))
        assertFalse(result.isDuplicate)
        assertEquals(1, result.possibleMatches.size)
        assertEquals("possible", result.possibleMatches[0].visualStrength)
    }

    @Test
    fun `exact plus visual merge keeps the visual numbers`() {
        // Same file twice: the exact call has no similarity, the visual
        // call is 3/3 at 100% — the merged match must show the visual
        // numbers, not "0% similar (0/3 hashes: unknown)".
        val existing = item(sha256 = "deadbeef", pHash = zeros1024, aHash = zeros64, dHash = zeros64)
        val result = checkImageDuplicates(newImage(sha256 = "deadbeef"), listOf(existing))
        assertTrue(result.isDuplicate)
        val match = result.allMatches.single()
        assertEquals(listOf("exact", "visual"), match.matchTypes)
        assertEquals("strong", match.visualStrength)
        assertEquals(3, match.matchCount)
        assertEquals(100.0, match.similarity ?: 0.0, 0.001)
        assertEquals(listOf("pHash", "aHash", "dHash"), match.matchedHashes)
        assertTrue(buildDuplicateError(result).contains("100.0% similar (3/3 hashes: pHash, aHash, dHash)"))
    }

    @Test
    fun `same source and page url is a context match`() {
        val meta = newImage().copy(
            sourceImageUrl = "https://cdn.example.com/a.jpg",
            sourcePageUrl = "https://example.com/post/1",
        )
        val existing = item(
            sourceImageUrl = "https://cdn.example.com/a.jpg",
            sourcePageUrl = "https://example.com/post/1",
        )
        val result = checkImageDuplicates(meta, listOf(existing))
        assertTrue(result.isDuplicate)
        assertNotNull(result.contextMatch)
    }

    @Test
    fun `system and vaulted rows never count`() {
        val system = item(id = "__imgvault_vault_config__", sha256 = "deadbeef")
        val result = checkImageDuplicates(newImage(sha256 = "deadbeef"), listOf(system))
        assertFalse(result.isDuplicate)
    }

    @Test
    fun `trashed row still counts as a duplicate`() {
        val trashed = item(sha256 = "deadbeef", deletedAt = "2026-11-30T00:00:00Z")
        val result = checkImageDuplicates(newImage(sha256 = "deadbeef"), listOf(trashed))
        assertTrue(result.isDuplicate)
        assertTrue(result.exactMatch?.inTrash == true)
    }

    @Test
    fun `video same filename and size blocks`() {
        val meta = NewFileMetadata(
            sha256 = "zzz", fileName = "clip.mp4", fileSize = 2048L, isVideo = true,
        )
        val match = findVideoDuplicate(
            meta,
            listOf(item(id = "v1", fileName = "clip.mp4", fileSize = 2048L, fileType = "video/mp4", isVideo = true)),
        )
        assertNotNull(match)
        assertEquals("Same video filename and file size", match?.matchReason)
    }

    @Test
    fun `video same page url blocks`() {
        val meta = NewFileMetadata(
            sha256 = "zzz", fileName = "other.mp4", fileSize = 999L,
            sourcePageUrl = "https://www.facebook.com/reel/123/?utm_source=share",
            isVideo = true,
        )
        val match = findVideoDuplicate(
            meta,
            listOf(
                item(
                    id = "v1", fileName = "clip.mp4", fileSize = 2048L,
                    fileType = "video/mp4", isVideo = true,
                    sourcePageUrl = "https://www.facebook.com/reel/123/",
                ),
            ),
        )
        assertNotNull(match)
        assertEquals("Same video source/page URL", match?.matchReason)
    }

    @Test
    fun `video with nothing in common is not a duplicate`() {
        val meta = NewFileMetadata(
            sha256 = "zzz", fileName = "a.mp4", fileSize = 111L, isVideo = true,
        )
        assertNull(
            findVideoDuplicate(
                meta,
                listOf(item(id = "v1", fileName = "b.mp4", fileSize = 222L, fileType = "video/mp4", isVideo = true)),
            ),
        )
    }

    @Test
    fun `link-extracted video blocked when its page url duplicates a gallery video`() {
        // 1.0.50 (verify 3a): a reel shared as a link extracts to a file
        // yt-dlp named — different filename, size and hash from the
        // gallery row — but the worker's video check still blocks it on
        // the shared page URL alone, before any upload.
        val meta = NewFileMetadata(
            sha256 = "different-hash",
            fileName = "Watch - user [ABC123].mp4",
            fileSize = 987654L,
            sourcePageUrl = "https://www.instagram.com/reel/ABC123/?utm_source=ig#frag",
            isVideo = true,
        )
        val match = findVideoDuplicate(
            meta,
            listOf(
                item(
                    id = "v1", fileName = "clip.mp4", fileSize = 2048L,
                    fileType = "video/mp4", isVideo = true,
                    sourcePageUrl = "https://www.instagram.com/reel/ABC123/",
                ),
            ),
        )
        assertNotNull(match)
        assertEquals("Same video source/page URL", match?.matchReason)
    }

    @Test
    fun `link-extracted video with a different reel url is not blocked`() {
        val meta = NewFileMetadata(
            sha256 = "different-hash",
            fileName = "Watch - user [ABC123].mp4",
            fileSize = 987654L,
            sourcePageUrl = "https://www.instagram.com/reel/ABC123/",
            isVideo = true,
        )
        assertNull(
            findVideoDuplicate(
                meta,
                listOf(
                    item(
                        id = "v1", fileName = "clip.mp4", fileSize = 2048L,
                        fileType = "video/mp4", isVideo = true,
                        sourcePageUrl = "https://www.instagram.com/reel/XYZ999/",
                    ),
                ),
            ),
        )
    }

    @Test
    fun `link-extracted video does not match an image row with the same page url`() {
        // the video check only compares video rows — a photo post saved
        // from the same page is the image check's business, not this one.
        val meta = NewFileMetadata(
            sha256 = "different-hash",
            fileName = "clip.mp4",
            fileSize = 987654L,
            sourcePageUrl = "https://www.facebook.com/share/p/abc",
            isVideo = true,
        )
        assertNull(
            findVideoDuplicate(
                meta,
                listOf(
                    item(
                        id = "i1", fileName = "photo.jpg", fileSize = 111L,
                        fileType = "image/jpeg", isVideo = false,
                        sourcePageUrl = "https://www.facebook.com/share/p/abc",
                    ),
                ),
            ),
        )
    }

    @Test
    fun `canonicalize strips tracking params and lowercases host`() {
        assertEquals(
            "https://example.com/post/1",
            canonicalizeLinkUrl("https://EXAMPLE.com/post/1/?utm_source=x&gclid=y#frag"),
        )
    }

    @Test
    fun `normalize keeps only essential params on fbcdn`() {
        assertEquals(
            "https://video.xx.fbcdn.net/v/123.mp4?fbid=9",
            normalizeUrlForDup("https://video.xx.fbcdn.net/v/123.mp4?oh=abc&fbid=9&oe=def"),
        )
        assertEquals(
            "https://i.imgur.com/a.jpg",
            normalizeUrlForDup("https://i.imgur.com/a.jpg?x=1&y=2"),
        )
    }

    @Test
    fun `hamming distance counts differing bits`() {
        assertEquals(0, hammingDistance(zeros64, zeros64))
        assertEquals(64, hammingDistance(zeros64, ones64))
        assertEquals(5, hammingDistance(zeros64, flip(zeros64, 5)))
    }
}
