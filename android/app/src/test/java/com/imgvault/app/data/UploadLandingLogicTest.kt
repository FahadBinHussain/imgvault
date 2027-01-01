package com.imgvault.app.data

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.UploadDestination
import com.imgvault.app.data.upload.UploadedHostCopy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.103 landing invariant: success = a visible gallery row
 * carrying the uploaded content identity. These pin the pure
 * decisions the insert runs — hash compatibility, candidate ids,
 * verification mismatches and the one-repair id.
 */
class UploadLandingLogicTest {

    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    private fun extra(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    private fun teraboxCopy() = UploadedHostCopy(
        destination = UploadDestination.TERABOX,
        watchUrl = "https://www.terabox.com/sharing/link?fidlist=[200]",
        directUrl = "https://dm.terabox.com/file?fid=1-2-200",
        fileId = "200",
        teraboxPath = "/dodo.jpg",
        teraboxFsId = "200",
    )

    private fun landedRow(
        sha256: String = hashB,
        fileSize: Long? = 1234L,
        deletedAt: String = "",
        extraJson: String = """{"teraboxPath":"/dodo.jpg","teraboxFsId":"200"}""",
    ) = MediaItem(
        id = "android-share-q1-${hashB.take(12)}",
        kind = "image",
        pageTitle = "dodo",
        fileName = "dodo.jpg",
        fileSize = fileSize,
        sha256 = sha256,
        deletedAt = deletedAt,
        extra = extra(extraJson),
    )

    @Test
    fun `same hash or either blank may share a row, different hashes may not`() {
        assertTrue(hashesCompatible(hashA, hashA))
        assertTrue(hashesCompatible(hashA.uppercase(), hashA))
        assertTrue(hashesCompatible("", hashB))
        assertTrue(hashesCompatible(hashA, ""))
        assertTrue(hashesCompatible("", ""))
        assertFalse(hashesCompatible(hashA, hashB))
    }

    @Test
    fun `trashed wrong content row is never chosen for different content`() {
        // the 1.0.103 defect: the earlier attempt's row holds the
        // wrong content and sits in trash; the retry's correct
        // content must land content-addressed, old row untouched
        val candidates = insertIdCandidates("android-share-q1", hashB)
        assertEquals(
            listOf(
                "android-share-q1",
                "android-share-q1-${hashB.take(12)}",
                "android-share-q1-$hashB",
            ),
            candidates,
        )
        val chosen = chooseInsertId(
            candidates,
            hashB,
            mapOf("android-share-q1" to hashA),
        )
        assertEquals("android-share-q1-${hashB.take(12)}", chosen)
    }

    @Test
    fun `same content reuses the requested row and blank hash never splits`() {
        val candidates = insertIdCandidates("android-share-q1", hashB)
        assertEquals(
            "android-share-q1",
            chooseInsertId(candidates, hashB, mapOf("android-share-q1" to hashB)),
        )
        assertEquals(
            "android-share-q1",
            chooseInsertId(candidates, "", mapOf("android-share-q1" to hashA)),
        )
        // no row anywhere: the requested id is the landing
        assertEquals(
            "android-share-q1",
            chooseInsertId(candidates, hashB, mapOf("android-share-q1" to null)),
        )
    }

    @Test
    fun `content addressed row with same hash upserts, different hash falls through`() {
        val candidates = insertIdCandidates("android-share-q1", hashB)
        val shortId = "android-share-q1-${hashB.take(12)}"
        assertEquals(
            shortId,
            chooseInsertId(
                candidates,
                hashB,
                mapOf("android-share-q1" to hashA, shortId to hashB),
            ),
        )
        // the 12-char row itself holds different content: the
        // full-hash id is next, neither row is overwritten
        assertEquals(
            "android-share-q1-$hashB",
            chooseInsertId(
                candidates,
                hashB,
                mapOf("android-share-q1" to hashA, shortId to hashA),
            ),
        )
        // every candidate conflicts: no landing, caller fails loudly
        assertNull(
            chooseInsertId(
                candidates,
                hashB,
                mapOf(
                    "android-share-q1" to hashA,
                    shortId to hashA,
                    "android-share-q1-$hashB" to hashA,
                ),
            ),
        )
    }

    @Test
    fun `content addressed id is deterministic and seed based without a hash`() {
        assertEquals(
            "android-share-q1-${hashB.take(12)}",
            contentAddressedInsertId("android-share-q1", hashB.uppercase()),
        )
        val seeded = contentAddressedInsertId("android-share-q1", "", "dodo.jpg|1234")
        assertEquals(
            seeded,
            contentAddressedInsertId("android-share-q1", "", "dodo.jpg|1234"),
        )
        assertTrue(seeded.startsWith("android-share-q1-"))
        assertEquals("android-share-q1".length + 13, seeded.length)
    }

    @Test
    fun `repair id always differs from the row that failed verification`() {
        // failed row is the requested id: repair is content-addressed
        assertEquals(
            "android-share-q1-${hashB.take(12)}",
            repairInsertId("android-share-q1", hashB, "seed"),
        )
        // failed row already IS the content address: repair appends
        // a seed hash instead of re-verifying the same broken row
        val failed = "android-share-q1-${hashB.take(12)}"
        val repair = repairInsertId(failed, hashB, "seed")
        assertTrue(repair != failed)
        assertTrue(repair.startsWith("$failed-"))
        // blank hash: seed-addressed, still fresh and deterministic
        val blankRepair = repairInsertId("android-share-q1", "", "dodo.jpg|1234")
        assertTrue(blankRepair != "android-share-q1")
        assertEquals(
            blankRepair,
            repairInsertId("android-share-q1", "", "dodo.jpg|1234"),
        )

        // repair candidates: content address, full hash, seed hash —
        // none is the failed id, so a conflicting 12-char row does
        // not strand the repair
        val candidates = repairIdCandidates("android-share-q1", hashB, "seed")
        assertEquals(
            listOf(
                "android-share-q1-${hashB.take(12)}",
                "android-share-q1-$hashB",
            ),
            candidates.take(2),
        )
        assertEquals(3, candidates.size)
        assertTrue(candidates.none { it == "android-share-q1" })
        assertEquals(
            candidates,
            repairIdCandidates("android-share-q1", hashB, "seed"),
        )
    }

    @Test
    fun `verified row passes when visible with matching identity`() {
        val mismatches = landedRowMismatches(
            row = landedRow(),
            expectedId = "android-share-q1-${hashB.take(12)}",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun `missing trashed and vaulted rows all fail verification by name`() {
        val missing = landedRowMismatches(
            row = null,
            expectedId = "android-share-q1",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertEquals(1, missing.size)
        assertTrue(missing.single().contains("does not exist"))

        val trashed = landedRowMismatches(
            row = landedRow(deletedAt = "2027-01-01T00:00:00Z"),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertTrue(trashed.any { it.contains("in trash") })

        val vaulted = landedRowMismatches(
            row = landedRow(extraJson = """{"isVaulted":true,"teraboxPath":"/dodo.jpg"}"""),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertTrue(vaulted.any { it.contains("vaulted") })
    }

    @Test
    fun `hash and size mismatches fail verification, blank uploaded hash skips hash`() {
        val wrongHash = landedRowMismatches(
            row = landedRow(sha256 = hashA),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertTrue(wrongHash.any { it.contains("sha256 mismatch") })

        val blankRowHash = landedRowMismatches(
            row = landedRow(sha256 = ""),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertTrue(blankRowHash.any { it.contains("sha256 mismatch") })

        val wrongSize = landedRowMismatches(
            row = landedRow(fileSize = 999L),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertTrue(wrongSize.any { it.contains("file_size mismatch") })

        // no uploaded hash: identity rests on size + host copy
        val noHash = landedRowMismatches(
            row = landedRow(sha256 = hashA),
            expectedId = "x",
            uploadedSha256 = "",
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertEquals(emptyList<String>(), noHash)
    }

    @Test
    fun `a landed host identity must be stored on the row for every host shape`() {
        // row carries a different TeraBox file: the landed copy is
        // nowhere on it, so the gallery would show the wrong file
        val wrongCopy = landedRowMismatches(
            row = landedRow(
                extraJson = """{"teraboxPath":"/other.jpg","teraboxFsId":"999"}""",
            ),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(teraboxCopy()),
        )
        assertTrue(wrongCopy.any { it.contains("no landed host copy identity") })

        // telegram message id nested in videoHosts counts
        val telegram = landedRowMismatches(
            row = landedRow(
                extraJson = """{"videoHosts":{"telegram":{"messageId":"77","fileId":"file-a"}}}""",
            ),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(
                UploadedHostCopy(
                    destination = UploadDestination.TELEGRAM,
                    fileId = "file-a",
                    messageId = 77L,
                ),
            ),
        )
        assertEquals(emptyList<String>(), telegram)

        // imgbb url in extra counts; a copy with no identity at all
        // can never verify and says so
        val imgbb = landedRowMismatches(
            row = landedRow(extraJson = """{"imgbbUrl":"https://i.ibb.co/dodo.jpg"}"""),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(
                UploadedHostCopy(
                    destination = UploadDestination.IMGBB,
                    url = "https://i.ibb.co/dodo.jpg",
                ),
            ),
        )
        assertEquals(emptyList<String>(), imgbb)

        val noIdentity = landedRowMismatches(
            row = landedRow(),
            expectedId = "x",
            uploadedSha256 = hashB,
            uploadedSizeBytes = 1234L,
            copies = listOf(UploadedHostCopy(destination = UploadDestination.UDROP)),
        )
        assertTrue(noIdentity.any { it.contains("no landed host copy identity") })
    }
}
