package com.imgvault.app.data.resolve

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.UploadDestination
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parity #15: Resolve classification — protection sets are the point. */
class ResolveLogicTest {

    private fun extra(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    private fun video(id: String, extraJson: String = "{}") = MediaItem(
        id = id,
        kind = "video",
        isVideo = true,
        pageTitle = "Video $id",
        fileName = "$id.mp4",
        fileSize = 1_000_000L,
        fileType = "video/mp4",
        extra = extra(extraJson),
    )

    private fun udropFile(id: String, name: String, code: String = "code$id") =
        ResolveHostFile(
            destination = UploadDestination.UDROP,
            id = id,
            code = code,
            name = name,
            sizeBytes = 1_000_000L,
            url = "https://www.udrop.com/file/$code",
        )

    @Test
    fun `udrop found broken missing and orphan classify from one listing`() {
        val found = video(
            "v1",
            """{"videoHosts":{"udrop":{"watchUrl":"https://www.udrop.com/file/abc","fileId":"11"}}}""",
        )
        val broken = video(
            "v2",
            """{"videoHosts":{"udrop":{"watchUrl":"https://www.udrop.com/file/gone","fileId":"22"}}}""",
        )
        val missing = video("v3")
        val result = classifyListedHost(
            UploadDestination.UDROP,
            listOf(found, broken, missing),
            listOf(udropFile("11", "v1.mp4", "abc"), udropFile("33", "stray.mp4")),
        )
        assertEquals(1, result.foundCount)
        assertEquals(1, result.brokenCount)
        assertEquals(1, result.missingCount)
        assertEquals(1, result.orphanCount)
        assertTrue(result.orphansKnown)
        assertEquals("stray.mp4", result.entries.first {
            it.bucket == ResolveBucket.ORPHAN
        }.title)
    }

    @Test
    fun `trash vault scene and multi-link references protect files from orphans`() {
        val trash = video(
            "t1",
            """{"videoHosts":{"udrop":{"fileId":"41"}}}""",
        ).copy(deletedAt = "2026-12-01T00:00:00Z")
        val vault = video(
            "vault1",
            """{"isVaulted":true,"encryptedBlobHosts":[
                 {"host":"udrop","encryptedBlobFileId":"42",
                  "encryptedBlobUrl":"https://www.udrop.com/file/vaultcode"}]}""",
        )
        val multi = video(
            "m1",
            """{"udropLinks":[{"fileId":"43","url":"https://www.udrop.com/file/multi"}],
               "videoHosts":{"udrop":{"fileId":"44"}}}""",
        )
        val scene = MediaItem(
            id = "s1",
            kind = "scene",
            pageTitle = "Scene",
            fileName = "scene.spz",
            spzUrl = "https://www.udrop.com/file/scenecode",
            extra = extra(
                """{"sceneFiles":{"host":"udrop","udrop":{
                     "spz":{"fileId":"45","url":"https://www.udrop.com/file/scenecode"},
                     "texture":{"fileId":"46","url":"https://www.udrop.com/file/texcode"}}}}""",
            ),
        )
        val listed = listOf("41", "42", "43", "44", "45", "46", "47").map { id ->
            udropFile(id, "file$id.mp4")
        }
        val result = classifyListedHost(
            UploadDestination.UDROP,
            listOf(trash, vault, multi, scene),
            listed,
        )
        assertEquals(1, result.orphanCount)
        assertEquals("file47.mp4", result.entries.first {
            it.bucket == ResolveBucket.ORPHAN
        }.title)
        // trash + vault rows are never judged, the scene + multi rows are found
        assertEquals(2, result.foundCount)
        assertEquals(0, result.brokenCount)
    }

    @Test
    fun `scene orphan groups texture and standalone texture stays separate`() {
        val listed = listOf(
            udropFile("51", "room-scene.spz"),
            udropFile("52", "room-scene_texture.webp"),
            udropFile("53", "loose_texture.webp"),
        )
        val result = classifyListedHost(UploadDestination.UDROP, emptyList(), listed)
        assertEquals(2, result.orphanCount)
        val group = result.entries.first { it.file?.textureFiles?.isNotEmpty() == true }
        assertEquals("room-scene.spz", group.title)
        assertEquals(1, group.file?.textureFiles?.size)
    }

    @Test
    fun `terabox fs id is authoritative and same name duplicate is orphan`() {
        val item = video(
            "v1",
            """{"teraboxPath":"/clip.mp4","teraboxFsId":"100",
               "videoHosts":{"terabox":{"watchUrl":"https://www.terabox.com/sharing/link"}}}""",
        )
        val listed = listOf(
            ResolveHostFile(
                destination = UploadDestination.TERABOX,
                id = "200",
                name = "clip.mp4",
                path = "/clip.mp4",
                folder = "root",
            ),
        )
        val result = classifyListedHost(UploadDestination.TERABOX, listOf(item), listed)
        assertEquals(1, result.brokenCount)
        assertEquals(1, result.orphanCount)
    }

    @Test
    fun `terabox name-only claim is referenced and non-root files never orphan`() {
        val item = video(
            "v1",
            """{"teraboxPath":"/clip.mp4",
               "videoHosts":{"terabox":{"watchUrl":"https://www.terabox.com/sharing/link"}}}""",
        )
        val listed = listOf(
            ResolveHostFile(
                destination = UploadDestination.TERABOX,
                id = "200",
                name = "clip.mp4",
                path = "/clip.mp4",
                folder = "root",
            ),
            ResolveHostFile(
                destination = UploadDestination.TERABOX,
                id = "201",
                name = "other-tool.mp4",
                path = "/Other/other-tool.mp4",
                folder = "/Other",
            ),
        )
        val result = classifyListedHost(UploadDestination.TERABOX, listOf(item), listed)
        assertEquals(1, result.foundCount)
        assertEquals(0, result.orphanCount)
        assertEquals(1, result.excludedNonRootCount)
    }

    @Test
    fun `filemoon unsupported dismissed and audio rules hold`() {
        val rejected = video(
            "v1",
            """{"hostUnsupported":{"filemoon":{
                 "reason":"duration limit","durationSeconds":10,"recordedAt":"2026-12-01"}}}""",
        )
        val dismissed = video(
            "v2",
            """{"hostUnsupported":{"filemoon":{
                 "reason":"duration limit","dismissedAt":"2026-12-02"}}}""",
        )
        val audio = MediaItem(
            id = "a1",
            kind = "audio",
            pageTitle = "Song",
            fileName = "song.mp3",
            fileType = "audio/mpeg",
        )
        val result = classifyListedHost(
            UploadDestination.FILEMOON,
            listOf(rejected, dismissed, audio),
            emptyList(),
        )
        assertEquals(1, result.unsupportedCount)
        assertEquals(1, result.dismissedCount)
        assertEquals(0, result.missingCount)
    }

    @Test
    fun `telegram private channel orphans are unknown never zero`() {
        val item = video(
            "v1",
            """{"videoHosts":{"telegram":{"messageId":"77","fileId":"file-a"}}}""",
        )
        val result = classifyTelegram(
            allItems = listOf(item),
            listedMessageIds = null,
            probesByItemId = mapOf(
                "v1" to ResolveProbe(ResolveProbeStatus.FOUND, "getFile ok"),
            ),
            orphanNote = "private channel",
        )
        assertFalse(result.orphansKnown)
        assertEquals(0, result.orphanCount)
        assertEquals(1, result.foundCount)
        assertTrue(result.orphanNote.contains("private"))
    }

    @Test
    fun `telegram public orphans exclude trash and vault message ids`() {
        val live = video(
            "v1",
            """{"videoHosts":{"telegram":{"messageId":"10"}}}""",
        )
        val trash = video(
            "t1",
            """{"videoHosts":{"telegram":{"messageId":"11"}}}""",
        ).copy(deletedAt = "2026-12-01T00:00:00Z")
        val vault = video(
            "vault1",
            """{"isVaulted":true,"encryptedBlobHosts":[
                 {"host":"telegram","encryptedBlobMessageId":"12"}]}""",
        )
        val result = classifyTelegram(
            allItems = listOf(live, trash, vault),
            listedMessageIds = setOf(10L, 11L, 12L, 13L),
            probesByItemId = mapOf(
                "v1" to ResolveProbe(ResolveProbeStatus.FOUND, "listed"),
            ),
        )
        assertTrue(result.orphansKnown)
        assertEquals(1, result.orphanCount)
        assertEquals(13L, result.entries.first {
            it.bucket == ResolveBucket.ORPHAN
        }.file?.messageId)
    }

    @Test
    fun `image host probes classify and orphans stay unknown`() {
        val found = MediaItem(
            id = "i1", kind = "image", pageTitle = "One",
            fileName = "one.jpg", imgbbUrl = "https://i.ibb.co/one.jpg",
        )
        val broken = MediaItem(
            id = "i2", kind = "image", pageTitle = "Two",
            fileName = "two.jpg", imgbbUrl = "https://i.ibb.co/two.jpg",
        )
        val missing = MediaItem(
            id = "i3", kind = "image", pageTitle = "Three", fileName = "three.jpg",
        )
        val result = classifyProbedImageHost(
            UploadDestination.IMGBB,
            listOf(found, broken, missing),
            mapOf(
                "i1" to ResolveProbe(ResolveProbeStatus.FOUND, "200"),
                "i2" to ResolveProbe(ResolveProbeStatus.BROKEN, "404"),
            ),
        )
        assertEquals(1, result.foundCount)
        assertEquals(1, result.brokenCount)
        assertEquals(1, result.missingCount)
        assertFalse(result.orphansKnown)
        assertTrue(result.orphanNote.lowercase().contains("unknown"))
    }

    @Test
    fun `candidate ranking puts pending exact match first and flags stored`() {
        val orphan = udropFile("61", "holiday-video-final.mp4")
        val pending = video(
            "p1",
            """{"pendingUpload":true,"pendingUploadFileName":"holiday-video-final.mp4"}""",
        ).copy(pageTitle = "Holiday", fileName = "holiday-video-final.mp4")
        val stored = video(
            "s1",
            """{"videoHosts":{"udrop":{"fileId":"62"}}}""",
        ).copy(pageTitle = "Holiday video final", fileName = "holiday-video-final.mp4")
        val image = MediaItem(
            id = "i1", kind = "image", pageTitle = "Holiday",
            fileName = "holiday-video-final.jpg",
        )
        val candidates = rankResolveCandidates(
            orphan, listOf(stored, image, pending), "",
        )
        assertEquals("p1", candidates.first().item.id)
        assertTrue(candidates.first().pending)
        assertTrue(candidates.first { it.item.id == "s1" }.alreadyStored)
        assertFalse(candidates.any { it.item.id == "i1" })
    }

    @Test
    fun `without host copy blanks only the dead destination`() {
        val item = video(
            "v1",
            """{"teraboxPath":"/clip.mp4","teraboxFsId":"100",
               "videoHosts":{
                 "terabox":{"watchUrl":"https://www.terabox.com/x"},
                 "udrop":{"fileId":"11","watchUrl":"https://www.udrop.com/file/abc"}},
               "encryptedBlobHosts":[{"host":"terabox","path":"/vault.bin"}]}""",
        )
        val sanitized = withoutHostCopy(item, UploadDestination.TERABOX)
        assertEquals("", sanitized.teraboxPath)
        assertFalse(sanitized.videoHosts.containsKey("terabox"))
        assertTrue(sanitized.videoHosts.containsKey("udrop"))
        assertTrue(
            sanitized.extra.toString().contains("encryptedBlobHosts"),
        )
    }

    @Test
    fun `remove host copy extra keeps vault refs and other hosts`() {
        val item = video(
            "v1",
            """{"teraboxPath":"/clip.mp4","teraboxFsId":"100",
               "teraboxLinks":[{"path":"/old.mp4"}],
               "videoHosts":{
                 "terabox":{"watchUrl":"https://www.terabox.com/x"},
                 "udrop":{"fileId":"11"}},
               "encryptedBlobHosts":[{"host":"terabox","path":"/vault.bin"}]}""",
        )
        val cleaned = removeHostCopyExtra(item.extra, UploadDestination.TERABOX)
        val text = cleaned.toString()
        assertFalse(text.contains("teraboxPath"))
        assertFalse(text.contains("teraboxLinks"))
        assertTrue(text.contains("udrop"))
        assertTrue(text.contains("encryptedBlobHosts"))
        assertTrue(text.contains("/vault.bin"))
    }

    @Test
    fun `host unsupported dismiss round trips without deleting the flag`() {
        val item = video(
            "v1",
            """{"hostUnsupported":{"filemoon":{"reason":"too long"}}}""",
        )
        val dismissed = hostUnsupportedDismissedExtra(
            item, UploadDestination.FILEMOON, dismissed = true,
        )
        assertTrue(dismissed.toString().contains("dismissedAt"))
        assertTrue(dismissed.toString().contains("too long"))
        val undismissed = hostUnsupportedDismissedExtra(
            item.copy(extra = dismissed), UploadDestination.FILEMOON, dismissed = false,
        )
        assertFalse(undismissed.toString().contains("dismissedAt"))
        assertTrue(undismissed.toString().contains("hostUnsupported"))
    }

    @Test
    fun `code extraction reads the three host url shapes`() {
        assertEquals("abc123", extractUdropCode("https://www.udrop.com/file/abc123"))
        assertEquals("xyz789", extractFilemoonCode("https://filemoon.sx/d/xyz789"))
        assertEquals(
            "987654",
            extractTeraBoxFsId("https://dm.terabox.com/file?fid=111-222-987654"),
        )
    }

    @Test
    fun `orphan gallery plan is deterministic from host file identity`() {
        val file = ResolveHostFile(
            destination = UploadDestination.TERABOX,
            id = "200",
            name = "dodo-lulu.jpg",
            sizeBytes = 1234L,
            path = "/dodo-lulu.jpg",
            folder = "root",
        )
        val plan = orphanGalleryPlan(file)
        assertEquals(plan, orphanGalleryPlan(file))
        assertTrue(plan.id.startsWith("android-orphan-terabox-"))
        assertEquals("dodo-lulu", plan.title)
        assertEquals("dodo-lulu.jpg", plan.fileName)
        assertEquals("image/jpeg", plan.mimeType)
        assertEquals("image", plan.kind)
        assertFalse(plan.isVideo)
        assertEquals(1234L, plan.sizeBytes)
        // a different host file is a different row, never a merge
        assertTrue(plan.id != orphanGalleryPlan(file.copy(id = "201", path = "/other.jpg")).id)
    }

    @Test
    fun `orphan gallery plan derives kind and mime from the extension`() {
        val videoPlan = orphanGalleryPlan(
            ResolveHostFile(
                destination = UploadDestination.UDROP,
                id = "11",
                code = "abc",
                name = "clip.webm",
                sizeBytes = 5000L,
                url = "https://www.udrop.com/file/abc",
            ),
        )
        assertEquals("video", videoPlan.kind)
        assertTrue(videoPlan.isVideo)
        assertEquals("video/webm", videoPlan.mimeType)
        assertEquals("clip", videoPlan.title)

        val audioPlan = orphanGalleryPlan(
            ResolveHostFile(
                destination = UploadDestination.TERABOX,
                id = "300",
                name = "song.mp3",
                path = "/song.mp3",
                folder = "root",
            ),
        )
        assertEquals("audio", audioPlan.kind)
        assertEquals("audio/mpeg", audioPlan.mimeType)
        assertEquals(0L, audioPlan.sizeBytes)

        val scenePlan = orphanGalleryPlan(
            ResolveHostFile(
                destination = UploadDestination.UDROP,
                id = "12",
                name = "room.spz",
                sizeBytes = 8192L,
            ),
        )
        assertEquals("scene", scenePlan.kind)
        assertEquals("model/spz", scenePlan.mimeType)

        // telegram orphan: only a message id is known, the plan
        // names the post and defaults the kind honestly
        val telegramPlan = orphanGalleryPlan(
            ResolveHostFile(
                destination = UploadDestination.TELEGRAM,
                name = "Telegram post 77",
                messageId = 77L,
            ),
        )
        assertTrue(telegramPlan.id.startsWith("android-orphan-telegram-"))
        assertEquals("Telegram post 77", telegramPlan.title)
        assertEquals("image", telegramPlan.kind)
        assertEquals("application/octet-stream", telegramPlan.mimeType)
    }

    @Test
    fun `found entry flags a host size that differs from the row`() {
        val item = video(
            "v1",
            """{"videoHosts":{"udrop":{"watchUrl":"https://www.udrop.com/file/abc","fileId":"11"}}}""",
        )
        // row claims 1_000_000 bytes; the listed host file is smaller
        val listed = listOf(udropFile("11", "v1.mp4", "abc").copy(sizeBytes = 999L))
        val result = classifyListedHost(
            UploadDestination.UDROP,
            listOf(item),
            listed,
        )
        assertEquals(1, result.foundCount)
        val found = result.entries.first { it.bucket == ResolveBucket.FOUND }
        assertTrue(found.reason.contains("size mismatch"))
        assertTrue(found.reason.contains("1000000"))
        assertTrue(found.reason.contains("999"))
    }

    @Test
    fun `size mismatch reason needs both sizes and a real difference`() {
        assertEquals(null, sizeMismatchReason(100L, 100L))
        assertEquals(null, sizeMismatchReason(null, 100L))
        assertEquals(null, sizeMismatchReason(100L, null))
        assertTrue(sizeMismatchReason(100L, 99L)?.contains("size mismatch") == true)
    }
}
