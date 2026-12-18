package com.imgvault.app.data.upload

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity #14: missing-host retry eligibility — every refusal named. */
class MissingHostRetryTest {

    private fun extra(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    private val allConfigured = MissingHostRetryConfig(
        terabox = true, telegram = true, imgbb = true,
        pixvid = true, filemoon = true, udrop = true,
    )

    private val videoOnTerabox = MediaItem(
        id = "v1",
        kind = "video",
        isVideo = true,
        fileName = "clip.mp4",
        fileSize = 10_000_000L,
        fileType = "video/mp4",
        extra = extra(
            """{"teraboxPath":"/ImgVault/clip.mp4","teraboxFsId":"123",
               "videoHosts":{"terabox":{"watchUrl":"https://www.terabox.com/main?path=/x"}}}""",
        ),
    )

    @Test
    fun `missing capable host with a surviving copy is eligible`() {
        val plan = missingHostRetryPlan(
            videoOnTerabox, UploadDestination.FILEMOON, allConfigured,
        )
        assertTrue(plan.eligible)
        assertEquals(MissingHostSourceKind.TERABOX_MINT, plan.sourceKind)
        assertEquals("TeraBox", plan.sourceLabel)
    }

    @Test
    fun `already stored host is not retryable`() {
        val plan = missingHostRetryPlan(
            videoOnTerabox, UploadDestination.TERABOX, allConfigured,
        )
        assertFalse(plan.eligible)
        assertTrue(plan.reason.contains("Already stored"))
    }

    @Test
    fun `unsupported kind names the capability reason`() {
        val plan = missingHostRetryPlan(
            videoOnTerabox, UploadDestination.IMGBB, allConfigured,
        )
        assertFalse(plan.eligible)
        assertTrue(plan.reason.contains("can't take this video"))
    }

    @Test
    fun `missing key names settings`() {
        val plan = missingHostRetryPlan(
            videoOnTerabox,
            UploadDestination.FILEMOON,
            allConfigured.copy(filemoon = false),
        )
        assertFalse(plan.eligible)
        assertTrue(plan.reason.contains("No Filemoon API key in Settings"))
    }

    @Test
    fun `over-cap file is refused with the cap named`() {
        val big = videoOnTerabox.copy(fileSize = 60L * 1024 * 1024)
        val plan = missingHostRetryPlan(
            big, UploadDestination.TELEGRAM, allConfigured,
        )
        assertFalse(plan.eligible)
        assertTrue(plan.reason.contains("Telegram"))
        assertTrue(plan.reason.contains("50.0 MB"))
    }

    @Test
    fun `watch-page-only item has no surviving source`() {
        val watchOnly = MediaItem(
            id = "v2",
            kind = "video",
            isVideo = true,
            fileName = "clip.mp4",
            fileSize = 1_000_000L,
            fileType = "video/mp4",
            filemoonWatchUrl = "https://filemoon.example/d/abc",
            extra = extra(
                """{"videoHosts":{"filemoon":{"watchUrl":"https://filemoon.example/d/abc"}}}""",
            ),
        )
        val plan = missingHostRetryPlan(
            watchOnly, UploadDestination.UDROP, allConfigured,
        )
        assertFalse(plan.eligible)
        assertTrue(plan.reason.contains("No surviving copy"))
    }

    @Test
    fun `image retries from the source image when no host copy survives`() {
        val image = MediaItem(
            id = "i1",
            kind = "image",
            fileName = "photo.jpg",
            fileSize = 500_000L,
            fileType = "image/jpeg",
            sourceImageUrl = "https://cdn.example.com/photo.jpg",
        )
        val plan = missingHostRetryPlan(
            image, UploadDestination.IMGBB, allConfigured,
        )
        assertTrue(plan.eligible)
        assertEquals(MissingHostSourceKind.SOURCE_IMAGE, plan.sourceKind)
    }

    @Test
    fun `vaulted and trashed items refuse`() {
        val vaulted = videoOnTerabox.copy(
            extra = extra("""{"isVaulted":true,"encryptedMetadata":"x"}"""),
        )
        assertTrue(
            missingHostRetryPlan(vaulted, UploadDestination.UDROP, allConfigured)
                .reason.contains("Vaulted"),
        )
        val trashed = videoOnTerabox.copy(deletedAt = "2026-12-18T00:00:00Z")
        assertTrue(
            missingHostRetryPlan(trashed, UploadDestination.UDROP, allConfigured)
                .reason.contains("trash"),
        )
    }

    @Test
    fun `scene missing host retries the bundle from the stored host`() {
        val scene = MediaItem(
            id = "s1",
            kind = "scene",
            fileName = "room.spz",
            spzUrl = "https://udrop.link/room.spz",
            spzFileSize = 5_000_000L,
            textureUrl = "https://udrop.link/texture.webp",
            textureFileSize = 200_000L,
            extra = extra(
                """{"sceneFiles":{"host":"udrop",
                   "udrop":{"spz":{"fileId":"u1","filename":"room.spz"},
                            "texture":{"fileId":"u2","filename":"texture.webp"}}},
                   "videoHosts":{"udrop":{"watchUrl":"https://udrop.link/room",
                                           "directUrl":"https://udrop.link/room.spz",
                                           "fileId":"u1"}}}""",
            ),
        )
        assertEquals(setOf("udrop"), storedSceneHostKeys(scene))
        val plan = missingHostRetryPlan(
            scene, UploadDestination.TERABOX, allConfigured,
        )
        assertTrue(plan.eligible)
        assertEquals(MissingHostSourceKind.SCENE_BUNDLE, plan.sourceKind)
        val stored = missingHostRetryPlan(
            scene, UploadDestination.UDROP, allConfigured,
        )
        assertFalse(stored.eligible)
        assertTrue(stored.reason.contains("Already stored"))
    }

    @Test
    fun `scene with an unrecoverable texture refuses loudly`() {
        val scene = MediaItem(
            id = "s2",
            kind = "scene",
            fileName = "room.spz",
            spzUrl = "https://t.me/c/123/9",
            spzFileSize = 5_000_000L,
            textureUrl = "https://t.me/c/123/10",
            textureFileSize = 200_000L,
            extra = extra(
                """{"sceneFiles":{"host":"telegram",
                   "telegram":{"spz":{"fileId":"tg1","filename":"room.spz"}}}}""",
            ),
        )
        val plan = missingHostRetryPlan(
            scene, UploadDestination.UDROP, allConfigured,
        )
        assertFalse(plan.eligible)
        assertTrue(plan.reason.contains("texture cannot be recovered"))
    }

    @Test
    fun `broken copy re-upload plans from the surviving copy not the dead one`() {
        // stored on TeraBox (broken) + uDrop (surviving): the plain
        // plan refuses "already stored", the broken plan blanks the
        // dead destination and sources from uDrop
        val item = MediaItem(
            id = "v9",
            kind = "video",
            isVideo = true,
            fileName = "clip.mp4",
            fileSize = 10_000_000L,
            fileType = "video/mp4",
            udropWatchUrl = "https://www.udrop.com/file/abc",
            extra = extra(
                """{"teraboxPath":"/clip.mp4","teraboxFsId":"123",
                   "videoHosts":{
                     "terabox":{"watchUrl":"https://www.terabox.com/main?path=/x"},
                     "udrop":{"watchUrl":"https://www.udrop.com/file/abc","fileId":"u9"}}}""",
            ),
        )
        val plain = missingHostRetryPlan(
            item, UploadDestination.TERABOX, allConfigured,
        )
        assertFalse(plain.eligible)
        val broken = brokenHostRetryPlan(
            item, UploadDestination.TERABOX, allConfigured,
        )
        assertTrue(broken.eligible)
        assertEquals("uDrop", broken.sourceLabel)
    }
}
