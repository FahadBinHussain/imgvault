package com.imgvault.app.data.upload

import android.media.ExifInterface
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * EXIF extraction at intake (parity #38).
 *
 * The extension runs exifr over every image blob with ALL segments on
 * (exif + iptc + xmp + jfif + icc + tiff, `reviveValues: true`) and
 * stores the whole object in `exif_metadata` — GPS included, nothing
 * stripped. Android has no exifr; the framework [ExifInterface]
 * reads the TIFF/EXIF/GPS tags, which is the part the detail screen
 * and the creation-date derivation actually use. IPTC/XMP/JFIF/ICC
 * segments are NOT read on Android — a real difference from the
 * extension, named here instead of silently pretending parity.
 *
 * Keys and value shapes mirror exifr's revived output so both
 * platforms' rows read the same in Technical: exifr renames
 * (DateTime → ModifyDate, DateTimeDigitized → CreateDate,
 * ISOSpeedRatings → ISO, PixelXDimension → ExifImageWidth), numbers
 * stay numbers (rationals divide out), dates become ISO instants,
 * GPS becomes decimal degrees under GPSLatitude/GPSLongitude plus
 * exifr's computed latitude/longitude.
 *
 * A parse failure never blocks the upload — the extension catches
 * and continues the same way — but it is logged with the reason, and
 * the row honestly carries no EXIF ("None stored" in Technical).
 */

/** how one raw EXIF tag value revives into the stored JSON */
enum class ExifValueKind { TEXT, INT, DOUBLE, RATIONAL, DATE }

/** raw tag name → (exifr key, revive kind) */
val EXIF_TAG_MAP: Map<String, Pair<String, ExifValueKind>> =
    mapOf<String, Pair<String, ExifValueKind>>(
    ExifInterface.TAG_MAKE to ("Make" to ExifValueKind.TEXT),
    ExifInterface.TAG_MODEL to ("Model" to ExifValueKind.TEXT),
    ExifInterface.TAG_SOFTWARE to ("Software" to ExifValueKind.TEXT),
    ExifInterface.TAG_ARTIST to ("Artist" to ExifValueKind.TEXT),
    ExifInterface.TAG_COPYRIGHT to ("Copyright" to ExifValueKind.TEXT),
    ExifInterface.TAG_IMAGE_DESCRIPTION to ("ImageDescription" to ExifValueKind.TEXT),
    ExifInterface.TAG_USER_COMMENT to ("UserComment" to ExifValueKind.TEXT),
    ExifInterface.TAG_DATETIME to ("ModifyDate" to ExifValueKind.DATE),
    ExifInterface.TAG_DATETIME_ORIGINAL to ("DateTimeOriginal" to ExifValueKind.DATE),
    ExifInterface.TAG_DATETIME_DIGITIZED to ("CreateDate" to ExifValueKind.DATE),
    ExifInterface.TAG_OFFSET_TIME to ("OffsetTime" to ExifValueKind.TEXT),
    ExifInterface.TAG_OFFSET_TIME_ORIGINAL to ("OffsetTimeOriginal" to ExifValueKind.TEXT),
    ExifInterface.TAG_EXPOSURE_TIME to ("ExposureTime" to ExifValueKind.DOUBLE),
    ExifInterface.TAG_F_NUMBER to ("FNumber" to ExifValueKind.DOUBLE),
    ExifInterface.TAG_ISO_SPEED_RATINGS to ("ISO" to ExifValueKind.INT),
    ExifInterface.TAG_FOCAL_LENGTH to ("FocalLength" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM to
        ("FocalLengthIn35mmFilm" to ExifValueKind.INT),
    "LensMake" to ("LensMake" to ExifValueKind.TEXT),
    "LensModel" to ("LensModel" to ExifValueKind.TEXT),
    ExifInterface.TAG_FLASH to ("Flash" to ExifValueKind.INT),
    ExifInterface.TAG_WHITE_BALANCE to ("WhiteBalance" to ExifValueKind.INT),
    ExifInterface.TAG_METERING_MODE to ("MeteringMode" to ExifValueKind.INT),
    ExifInterface.TAG_EXPOSURE_PROGRAM to ("ExposureProgram" to ExifValueKind.INT),
    ExifInterface.TAG_EXPOSURE_BIAS_VALUE to ("ExposureBiasValue" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_MAX_APERTURE_VALUE to ("MaxApertureValue" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_BRIGHTNESS_VALUE to ("BrightnessValue" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_LIGHT_SOURCE to ("LightSource" to ExifValueKind.INT),
    ExifInterface.TAG_COLOR_SPACE to ("ColorSpace" to ExifValueKind.INT),
    ExifInterface.TAG_PIXEL_X_DIMENSION to ("ExifImageWidth" to ExifValueKind.INT),
    ExifInterface.TAG_PIXEL_Y_DIMENSION to ("ExifImageHeight" to ExifValueKind.INT),
    ExifInterface.TAG_IMAGE_WIDTH to ("ImageWidth" to ExifValueKind.INT),
    ExifInterface.TAG_IMAGE_LENGTH to ("ImageHeight" to ExifValueKind.INT),
    ExifInterface.TAG_ORIENTATION to ("Orientation" to ExifValueKind.INT),
    ExifInterface.TAG_X_RESOLUTION to ("XResolution" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_Y_RESOLUTION to ("YResolution" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_RESOLUTION_UNIT to ("ResolutionUnit" to ExifValueKind.INT),
    ExifInterface.TAG_GPS_ALTITUDE to ("GPSAltitude" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_GPS_ALTITUDE_REF to ("GPSAltitudeRef" to ExifValueKind.INT),
    ExifInterface.TAG_GPS_IMG_DIRECTION to ("GPSImgDirection" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_GPS_SPEED to ("GPSSpeed" to ExifValueKind.RATIONAL),
    ExifInterface.TAG_GPS_DATESTAMP to ("GPSDateStamp" to ExifValueKind.TEXT),
    ExifInterface.TAG_GPS_TIMESTAMP to ("GPSTimeStamp" to ExifValueKind.TEXT),
)

private val EXIF_DATE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")

/** "28/10" → 2.8, "72/1" → 72.0; a zero denominator is no value, not NaN */
fun parseExifRational(raw: String): Double? {
    val parts = raw.trim().split('/')
    if (parts.size == 1) return parts[0].toDoubleOrNull()
    if (parts.size != 2) return null
    val numerator = parts[0].trim().toDoubleOrNull() ?: return null
    val denominator = parts[1].trim().toDoubleOrNull() ?: return null
    if (denominator == 0.0) return null
    return numerator / denominator
}

/**
 * An EXIF date ("2026:12:18 10:22:54", no zone in the file) as an ISO
 * instant — read in [zone], the same local-time reading exifr's
 * revived Date gets when it serializes. Unparseable = null, the tag
 * is dropped rather than stored as garbage.
 */
fun parseExifDate(raw: String, zone: ZoneId = ZoneId.systemDefault()): String? =
    runCatching {
        LocalDateTime.parse(raw.trim(), EXIF_DATE_FORMAT)
            .atZone(zone).toInstant().toString()
    }.getOrNull()

/**
 * The stored EXIF object from raw tag values — pure, so the shape is
 * pinned by tests without a camera file. [latitude]/[longitude] are
 * the decimal degrees (ExifInterface.getLatLong on device); they
 * land under GPSLatitude/GPSLongitude AND exifr's computed
 * latitude/longitude. Nothing is stripped — GPS included, exactly
 * like the extension stores it. Empty in, null out: no EXIF is an
 * honest null column, not an empty object pretending to be metadata.
 */
fun buildExifJson(
    tags: Map<String, String>,
    latitude: Double? = null,
    longitude: Double? = null,
    zone: ZoneId = ZoneId.systemDefault(),
): String? {
    val obj = buildJsonObject {
        for ((tag, spec) in EXIF_TAG_MAP) {
            val raw = tags[tag]?.trim().orEmpty()
            if (raw.isEmpty()) continue
            val (key, kind) = spec
            when (kind) {
                ExifValueKind.TEXT -> put(key, JsonPrimitive(raw))
                ExifValueKind.INT -> {
                    // not an Elvis chain: put() returns the PREVIOUS
                    // value (null first time), so `?.let{} ?: ...`
                    // would run the double branch too and overwrite
                    // 400 with 400.0
                    val intValue = raw.toIntOrNull()
                    if (intValue != null) {
                        put(key, JsonPrimitive(intValue))
                    } else {
                        raw.toDoubleOrNull()?.let { put(key, JsonPrimitive(it)) }
                    }
                }
                ExifValueKind.DOUBLE -> raw.toDoubleOrNull()?.let { put(key, JsonPrimitive(it)) }
                ExifValueKind.RATIONAL -> parseExifRational(raw)?.let {
                    put(key, JsonPrimitive(it))
                }
                ExifValueKind.DATE -> parseExifDate(raw, zone)?.let {
                    put(key, JsonPrimitive(it))
                }
            }
        }
        if (latitude != null && longitude != null) {
            put("GPSLatitude", JsonPrimitive(latitude))
            put("GPSLongitude", JsonPrimitive(longitude))
            put("latitude", JsonPrimitive(latitude))
            put("longitude", JsonPrimitive(longitude))
        }
    }
    return if (obj.isEmpty()) null else obj.toString()
}

/**
 * The creation date EXIF claims, in the extension's priority
 * (DateTimeOriginal → ModifyDate → CreateDate — its
 * `metadata.exifMetadata?.DateTimeOriginal || DateTime || CreateDate`),
 * with the key that supplied it so the source column can name it.
 */
fun exifCreationDate(exifJson: String?): Pair<String, String>? {
    if (exifJson.isNullOrBlank()) return null
    val obj = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(exifJson) as? JsonObject
    }.getOrNull() ?: return null
    for (key in listOf("DateTimeOriginal", "ModifyDate", "CreateDate")) {
        val value = (obj[key] as? JsonPrimitive)?.content.orEmpty()
        if (value.isNotEmpty()) return value to key
    }
    return null
}

/**
 * Read one image file's EXIF on device. Failure is logged with its
 * reason and returns null — the upload continues without EXIF, the
 * extension's exact behavior, never a silent pretend-success.
 */
fun extractExifJson(file: File): String? {
    return try {
        val exif = ExifInterface(file.absolutePath)
        val tags = EXIF_TAG_MAP.keys.mapNotNull { tag ->
            exif.getAttribute(tag)?.let { tag to it }
        }.toMap()
        val latLong = FloatArray(2)
        val hasGps = exif.getLatLong(latLong)
        buildExifJson(
            tags = tags,
            latitude = if (hasGps) latLong[0].toDouble() else null,
            longitude = if (hasGps) latLong[1].toDouble() else null,
        )
    } catch (error: Exception) {
        Log.w(
            "ImgVault",
            "EXIF extraction failed for ${file.name}: " +
                "${error.message ?: error::class.java.simpleName} — row will carry no EXIF",
        )
        null
    }
}
