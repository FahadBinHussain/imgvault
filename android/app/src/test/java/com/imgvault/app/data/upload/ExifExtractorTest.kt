package com.imgvault.app.data.upload

import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the EXIF shape (parity #38): exifr key names and revived
 * value types, GPS decimal degrees kept (nothing stripped, like the
 * extension), no EXIF = null, and the creation-date priority.
 */
class ExifExtractorTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    @Test
    fun `tags revive to exifr keys and types`() {
        val json = buildExifJson(
            tags = mapOf(
                "Make" to "samsung",
                "Model" to "SM-S928B",
                "DateTime" to "2026:12:18 10:22:54",
                "DateTimeOriginal" to "2026:12:17 09:00:00",
                "DateTimeDigitized" to "2026:12:17 09:00:01",
                "ISOSpeedRatings" to "400",
                "FNumber" to "1.8",
                "FocalLength" to "24/1",
                "ExposureBiasValue" to "-1/3",
                "PixelXDimension" to "3000",
                "Orientation" to "1",
            ),
            zone = utc,
        )!!
        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals("samsung", (obj["Make"] as JsonPrimitive).content)
        assertEquals("2026-12-18T10:22:54Z", (obj["ModifyDate"] as JsonPrimitive).content)
        assertEquals(
            "2026-12-17T09:00:00Z",
            (obj["DateTimeOriginal"] as JsonPrimitive).content,
        )
        assertEquals("2026-12-17T09:00:01Z", (obj["CreateDate"] as JsonPrimitive).content)
        assertEquals(400, (obj["ISO"] as JsonPrimitive).content.toInt())
        assertEquals(1.8, (obj["FNumber"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(24.0, (obj["FocalLength"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(
            -1.0 / 3.0,
            (obj["ExposureBiasValue"] as JsonPrimitive).content.toDouble(),
            0.0001,
        )
        assertEquals(3000, (obj["ExifImageWidth"] as JsonPrimitive).content.toInt())
        // raw tag names do not leak beside the exifr keys
        assertNull(obj["ISOSpeedRatings"])
        assertNull(obj["DateTime"])
    }

    @Test
    fun `gps is kept as decimal degrees like the extension`() {
        val json = buildExifJson(
            tags = mapOf("Make" to "samsung"),
            latitude = 23.8103,
            longitude = 90.4125,
            zone = utc,
        )!!
        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals(23.8103, (obj["GPSLatitude"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(90.4125, (obj["GPSLongitude"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(23.8103, (obj["latitude"] as JsonPrimitive).content.toDouble(), 0.0)
        assertEquals(90.4125, (obj["longitude"] as JsonPrimitive).content.toDouble(), 0.0)
    }

    @Test
    fun `no tags and no gps is an honest null`() {
        assertNull(buildExifJson(emptyMap(), zone = utc))
        assertNull(buildExifJson(mapOf("Make" to "  "), zone = utc))
        // unparseable values drop instead of storing garbage
        assertNull(
            buildExifJson(
                mapOf("FNumber" to "abc", "DateTimeOriginal" to "not a date"),
                zone = utc,
            ),
        )
    }

    @Test
    fun `rational parsing handles plain and zero denominator`() {
        assertEquals(2.8, parseExifRational("28/10")!!, 0.0)
        assertEquals(72.0, parseExifRational("72")!!, 0.0)
        assertNull(parseExifRational("1/0"))
        assertNull(parseExifRational("a/b"))
    }

    @Test
    fun `creation date priority matches the extension`() {
        val all = buildExifJson(
            tags = mapOf(
                "DateTime" to "2026:12:18 10:00:00",
                "DateTimeOriginal" to "2026:12:17 09:00:00",
                "DateTimeDigitized" to "2026:12:16 08:00:00",
            ),
            zone = utc,
        )
        assertEquals(
            "2026-12-17T09:00:00Z" to "DateTimeOriginal",
            exifCreationDate(all),
        )
        val modifyOnly = buildExifJson(
            tags = mapOf("DateTime" to "2026:12:18 10:00:00"),
            zone = utc,
        )
        assertEquals("2026-12-18T10:00:00Z" to "ModifyDate", exifCreationDate(modifyOnly))
        assertNull(exifCreationDate(null))
        assertNull(exifCreationDate("""{"Make":"samsung"}"""))
    }
}
