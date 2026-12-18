package com.imgvault.app.data

import com.imgvault.app.data.model.MediaItem
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins detail field editing (parity #32): validation names the bad
 * field, the targeted UPDATE sets only named columns + updated_at,
 * host-URL edits sync extra.imageHosts like the web PATCH, and the
 * optimistic copy matches what the SQL stores.
 */
class DetailEditTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    private fun extra(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    @Test
    fun `tags normalize trim dedupe and drop blanks`() {
        assertEquals(
            listOf("Field", "reel"),
            normalizeEditTags(listOf(" Field ", "field", "", "reel", " reel ")),
        )
    }

    @Test
    fun `validation names bad urls dates and blank link url`() {
        assertTrue(
            validateDetailEdits(DetailEdits(sourcePageUrl = "notaurl"))!!
                .contains("Source page URL"),
        )
        assertTrue(
            validateDetailEdits(DetailEdits(creationDate = "18-12-2026"))!!
                .contains("Creation date"),
        )
        assertTrue(
            validateDetailEdits(DetailEdits(linkUrl = "  "))!!.contains("Link URL"),
        )
        assertNull(
            validateDetailEdits(
                DetailEdits(
                    pageTitle = "x",
                    creationDate = "2026-12-18",
                    sourcePageUrl = "",
                    linkUrl = "https://example.com/a",
                ),
            ),
        )
    }

    @Test
    fun `creation date parses date iso and neon shapes`() {
        assertEquals("", parseEditCreationDate("  ", utc))
        assertEquals(
            "2026-12-18T00:00:00Z",
            parseEditCreationDate("2026-12-18", utc),
        )
        assertEquals(
            "2026-12-18T10:22:54Z",
            parseEditCreationDate("2026-12-18 10:22:54+00", utc),
        )
        assertNull(parseEditCreationDate("yesterday", utc))
        assertEquals(
            "2026-12-18",
            editCreationDateText("2026-12-18T10:22:54Z", utc),
        )
        assertEquals("", editCreationDateText("", utc))
    }

    @Test
    fun `update sets only named columns and bumps updated_at`() {
        val (sql, params) = buildDetailEditQuery(
            id = "item-1",
            edits = DetailEdits(
                pageTitle = " New title ",
                description = "desc",
                tags = listOf("a", "A", " b "),
                creationDate = "2026-12-18",
                sourcePageUrl = "https://example.com/p",
                sourceImageUrl = "",
            ),
            currentExtra = JsonObject(emptyMap()),
            zone = utc,
        )
        assertTrue(sql.startsWith("update public.media_items set "))
        assertTrue(sql.contains("page_title = \$2"))
        assertTrue(sql.contains("tags = \$4::jsonb"))
        assertTrue(sql.contains("creation_date = \$5"))
        assertTrue(sql.contains("creation_date_source = 'Manual edit (Android)'"))
        assertTrue(sql.contains("updated_at = now()"))
        assertTrue(sql.endsWith("where id = \$1 and deleted_at is null returning id"))
        assertEquals(JsonPrimitive("item-1"), params[0])
        assertEquals(JsonPrimitive("New title"), params[1])
        assertEquals(JsonPrimitive("""["a","b"]"""), params[3])
        assertEquals(JsonPrimitive("2026-12-18T00:00:00Z"), params[4])
        // untouched fields never appear
        assertTrue(!sql.contains("link_url"))
        assertTrue(!sql.contains("extra_metadata"))
    }

    @Test
    fun `clearing creation date nulls it and its source`() {
        val (sql, _) = buildDetailEditQuery(
            id = "item-1",
            edits = DetailEdits(creationDate = ""),
            currentExtra = JsonObject(emptyMap()),
            zone = utc,
        )
        assertTrue(sql.contains("creation_date = null"))
        assertTrue(sql.contains("creation_date_source = ''"))
    }

    @Test
    fun `link url edit recomputes canonical beside it`() {
        val (sql, params) = buildDetailEditQuery(
            id = "item-1",
            edits = DetailEdits(linkUrl = "https://example.com/a?utm_source=x"),
            currentExtra = JsonObject(emptyMap()),
            zone = utc,
        )
        assertTrue(sql.contains("link_url = \$2"))
        assertTrue(sql.contains("link_url_canonical = \$3"))
        assertEquals(JsonPrimitive("https://example.com/a?utm_source=x"), params[1])
        assertTrue((params[2] as JsonPrimitive).content.contains("example.com/a"))
    }

    @Test
    fun `host url edit syncs imageHosts and keeps delete handle`() {
        val current = extra(
            """{"imageHosts":{"imgbb":{"url":"https://i.ibb.co/old.jpg",
               "directUrl":"https://i.ibb.co/old.jpg",
               "deleteUrl":"https://ibb.co/delete/abc",
               "thumbnailUrl":"https://i.ibb.co/old-t.jpg"}},
               "imgbbUrl":"https://i.ibb.co/old.jpg"}""",
        )
        val (sql, params) = buildDetailEditQuery(
            id = "item-1",
            edits = DetailEdits(imgbbUrl = "https://i.ibb.co/new.jpg"),
            currentExtra = current,
            zone = utc,
        )
        assertTrue(sql.contains("imgbb_url = \$2"))
        assertTrue(sql.contains("extra_metadata = \$3::jsonb"))
        val written = Json.parseToJsonElement(
            (params[2] as JsonPrimitive).content,
        ).jsonObject
        val imgbb = written["imageHosts"]!!.jsonObject["imgbb"]!!.jsonObject
        assertEquals("https://i.ibb.co/new.jpg", (imgbb["url"] as JsonPrimitive).content)
        // web rule: an existing direct link is not silently replaced
        assertEquals("https://i.ibb.co/old.jpg", (imgbb["directUrl"] as JsonPrimitive).content)
        // the cleanup handle survives the edit
        assertEquals("https://ibb.co/delete/abc", (imgbb["deleteUrl"] as JsonPrimitive).content)
        assertEquals(
            "https://i.ibb.co/new.jpg",
            (written["imgbbUrl"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `clearing host url drops urls but keeps the delete handle entry`() {
        val current = extra(
            """{"imageHosts":{"pixvid":{"url":"https://pixvid.example/a",
               "deleteUrl":"https://pixvid.example/delete/a"}},
               "pixvidUrl":"https://pixvid.example/a"}""",
        )
        val next = syncImageHostUrl(current, "pixvid", "")
        val pixvid = next["imageHosts"]!!.jsonObject["pixvid"]!!.jsonObject
        assertNull(pixvid["url"])
        assertEquals(
            "https://pixvid.example/delete/a",
            (pixvid["deleteUrl"] as JsonPrimitive).content,
        )
        assertNull(next["pixvidUrl"])
    }

    @Test
    fun `optimistic copy matches stored normalization`() {
        val item = MediaItem(
            id = "item-1",
            kind = "image",
            pageTitle = "old",
            tags = listOf("a"),
            creationDate = "2026-01-01T00:00:00Z",
            creationDateSource = "EXIF DateTimeOriginal",
        )
        val edited = item.withEdits(
            DetailEdits(
                pageTitle = " new ",
                tags = listOf("B", "b", " c"),
                creationDate = "2026-12-18",
            ),
            zone = utc,
        )
        assertEquals("new", edited.pageTitle)
        assertEquals(listOf("B", "c"), edited.tags)
        assertEquals("2026-12-18T00:00:00Z", edited.creationDate)
        assertEquals("Manual edit (Android)", edited.creationDateSource)
    }

    @Test
    fun `trashed creation date edit requires the row still trashed`() {
        // parity #30: extension updateTrashedImage supports creationDate only
        val (sql, params) = buildDetailEditQuery(
            id = "item-9",
            edits = DetailEdits(creationDate = "2026-12-01"),
            currentExtra = JsonObject(emptyMap()),
            zone = utc,
            trashedOnly = true,
        )
        assertTrue(sql.contains("creation_date = \$2"))
        assertTrue(sql.endsWith("where id = \$1 and deleted_at is not null returning id"))
        assertEquals(JsonPrimitive("2026-12-01T00:00:00Z"), params[1])
    }
}
