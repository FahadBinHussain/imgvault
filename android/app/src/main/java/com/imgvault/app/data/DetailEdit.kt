package com.imgvault.app.data

import com.imgvault.app.data.model.MediaItem
import com.imgvault.app.data.upload.canonicalizeLinkUrl
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Detail field editing (parity #32) — the pure half.
 *
 * The extension edits description / source URLs / creationDate /
 * linkUrl / collection through a full-row upsert (`updateImageNeon`:
 * read the row, merge the updates, write the whole payload back).
 * The web lightbox edits pageTitle / creationDate / pixvidUrl /
 * imgbbUrl / sourceImageUrl / sourcePageUrl / description / tags /
 * collectionId through its PATCH route, which writes ONLY the named
 * columns (+ updated_at) and syncs `extra_metadata.imageHosts` when a
 * host URL moves (`buildExtraMetadataForImageEdits`).
 *
 * Android follows the web shape — a targeted column update — because
 * a full-row rewrite from the phone could clobber extra_metadata
 * mirrors another client wrote after this screen loaded. The column
 * set is the union both platforms edit: title, description, tags,
 * creationDate, source page/image URL, link URL (link kind), and the
 * two image-host URLs the web edits (pixvid/imgbb). Filemoon / uDrop
 * / TeraBox / Telegram URLs are editable NOWHERE (their ids live
 * beside the URLs — filecode, file_id, fs_id, messageId — and a
 * hand-typed URL would orphan the cleanup handle), so they stay
 * read-only here too.
 *
 * A null field means "not part of this edit" (the sheet only shows
 * the fields the kind carries); a blank string means "clear it",
 * stored as '' — the columns are NOT NULL DEFAULT '' except
 * creation_date, which clears to NULL like the web's
 * parseNullableTimestamp.
 */
data class DetailEdits(
    val pageTitle: String? = null,
    val description: String? = null,
    val tags: List<String>? = null,
    /** ISO-8601 instant text, or "" to clear; null = untouched */
    val creationDate: String? = null,
    val sourcePageUrl: String? = null,
    val sourceImageUrl: String? = null,
    /** link kind only; the canonical is recomputed beside it */
    val linkUrl: String? = null,
    /** image kind only — the web's two editable host URLs */
    val pixvidUrl: String? = null,
    val imgbbUrl: String? = null,
)

/** tags the way both platforms store them: trimmed, no blanks, no dupes */
fun normalizeEditTags(tags: List<String>): List<String> {
    val seen = mutableSetOf<String>()
    return tags.map { it.trim() }
        .filter { it.isNotEmpty() }
        .filter { seen.add(it.lowercase()) }
}

/** a URL field is blank (clear) or a real http(s) URL — nothing else saves */
fun isEditableUrl(value: String): Boolean {
    val text = value.trim()
    return text.isEmpty() ||
        text.startsWith("http://", ignoreCase = true) ||
        text.startsWith("https://", ignoreCase = true)
}

/**
 * The creation-date text the edit sheet accepts: blank (clear), a
 * plain date (`2026-12-18`, read as local midnight — the date picker
 * hands back UTC midnight and the sheet converts before calling), an
 * ISO local date-time, or a full ISO instant. Returns the ISO instant
 * to store, "" for clear, or null when the text is not a date — the
 * sheet names that instead of saving garbage into a timestamptz.
 */
fun parseEditCreationDate(
    raw: String,
    zone: ZoneId = ZoneId.systemDefault(),
): String? {
    val text = raw.trim()
    if (text.isEmpty()) return ""
    runCatching { return Instant.parse(text).toString() }
    runCatching {
        return LocalDateTime.parse(text).atZone(zone).toInstant().toString()
    }
    runCatching {
        return LocalDate.parse(text).atStartOfDay(zone).toInstant().toString()
    }
    // the stored shape Neon hands back ("2026-12-18 10:22:54.123+00")
    // must round-trip through the sheet untouched
    runCatching {
        val normalized = text.replace(' ', 'T')
            .replace(Regex("([+-]\\d{2})$"), "$1:00")
        return java.time.OffsetDateTime.parse(normalized).toInstant().toString()
    }
    return null
}

/** the date text the sheet opens with — local `yyyy-MM-dd`, blank when none */
fun editCreationDateText(
    stored: String,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val text = stored.trim()
    if (text.isEmpty()) return ""
    val instant = parseEditCreationDate(text, zone)?.takeIf { it.isNotEmpty() }
        ?: return text
    return Instant.parse(instant).atZone(zone).toLocalDate()
        .format(DateTimeFormatter.ISO_LOCAL_DATE)
}

/**
 * Validate one edit before anything is written. Returns the named
 * reason it cannot save, or null when it can. Loud, never a silent
 * trim-and-hope: a bad URL or date stops the save with its field
 * named.
 */
fun validateDetailEdits(edits: DetailEdits): String? {
    val urlFields = listOf(
        "Source page URL" to edits.sourcePageUrl,
        "Source image URL" to edits.sourceImageUrl,
        "Link URL" to edits.linkUrl,
        "Pixvid URL" to edits.pixvidUrl,
        "ImgBB URL" to edits.imgbbUrl,
    )
    for ((label, value) in urlFields) {
        if (value != null && !isEditableUrl(value)) {
            return "$label must be blank or start with http:// or https:// — got \"${value.trim()}\""
        }
    }
    if (edits.linkUrl != null && edits.linkUrl.isBlank()) {
        return "Link URL cannot be blank — a link item without its URL is nothing. " +
            "Move it to trash instead if it should go."
    }
    if (edits.creationDate != null && parseEditCreationDate(edits.creationDate) == null) {
        return "Creation date must be blank or a date like 2026-12-18 — got \"${edits.creationDate.trim()}\""
    }
    return null
}

/**
 * The web's `syncImageHostUrl` (`web/src/app/api/images/route.js`):
 * a new host URL lands in `extra_metadata.imageHosts.<key>.url`
 * beside the column, keeping the entry's other fields (deleteUrl,
 * thumbnailUrl — the cleanup handles stay); clearing the URL drops
 * url/displayUrl/directUrl from the entry and the entry itself when
 * nothing is left. displayUrl/directUrl only fill when empty, exactly
 * like the web — an existing direct link is not silently replaced by
 * a page URL the user typed.
 */
fun syncImageHostUrl(extra: JsonObject, key: String, nextUrl: String): JsonObject {
    val hosts = (extra["imageHosts"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    val current = (hosts[key] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    val url = nextUrl.trim()
    if (url.isNotEmpty()) {
        current["url"] = JsonPrimitive(url)
        if ((current["displayUrl"] as? JsonPrimitive)?.content.isNullOrEmpty()) {
            current["displayUrl"] = JsonPrimitive(url)
        }
        if ((current["directUrl"] as? JsonPrimitive)?.content.isNullOrEmpty()) {
            current["directUrl"] = JsonPrimitive(url)
        }
        hosts[key] = JsonObject(current)
    } else {
        current.remove("url")
        current.remove("displayUrl")
        current.remove("directUrl")
        val compacted = current.filterValues { value ->
            value !is JsonNull &&
                (value as? JsonPrimitive)?.content?.isNotEmpty() != false
        }
        if (compacted.isEmpty()) hosts.remove(key) else hosts[key] = JsonObject(compacted)
    }
    val next = extra.toMutableMap()
    if (hosts.isEmpty()) next.remove("imageHosts") else next["imageHosts"] = JsonObject(hosts)
    // the top-level mirrors the mapper falls back to must move too,
    // or a cleared column resurrects from extra on the next read
    if (url.isEmpty()) next.remove("${key}Url") else next["${key}Url"] = JsonPrimitive(url)
    return JsonObject(next)
}

/**
 * The targeted UPDATE as pure SQL + params (the insert builders'
 * pattern — the Neon call needs a database, the shape is pinned by
 * tests). Only the named fields are set, `updated_at` always bumps,
 * a trashed row refuses (`deleted_at is null` + RETURNING, so the
 * caller can name the refusal instead of pretending it saved).
 * [currentExtra] is the row's extra_metadata as read just before the
 * write — the host-URL sync merges over it, never over a stale copy
 * from when the screen opened.
 */
fun buildDetailEditQuery(
    id: String,
    edits: DetailEdits,
    currentExtra: JsonObject,
    zone: ZoneId = ZoneId.systemDefault(),
    /** trash detail (#30): the row must STILL be trashed, not live */
    trashedOnly: Boolean = false,
): Pair<String, List<JsonElement>> {
    val sets = mutableListOf<String>()
    val params = mutableListOf<JsonElement>(JsonPrimitive(id))
    fun bind(value: JsonElement): String {
        params += value
        return "\$${params.size}"
    }
    edits.pageTitle?.let { sets += "page_title = ${bind(JsonPrimitive(it.trim()))}" }
    edits.description?.let { sets += "description = ${bind(JsonPrimitive(it.trim()))}" }
    edits.tags?.let { tags ->
        val json = JsonArray(normalizeEditTags(tags).map { JsonPrimitive(it) }).toString()
        sets += "tags = ${bind(JsonPrimitive(json))}::jsonb"
    }
    edits.creationDate?.let { raw ->
        val parsed = parseEditCreationDate(raw, zone)
            ?: throw ImgVaultException(
                "Creation date must be blank or a date like 2026-12-18 — got \"${raw.trim()}\"",
            )
        if (parsed.isEmpty()) {
            sets += "creation_date = null"
            sets += "creation_date_source = ''"
        } else {
            sets += "creation_date = ${bind(JsonPrimitive(parsed))}"
            // honest provenance: a hand-set date says so, it does not
            // keep claiming "EXIF DateTimeOriginal" or "OS lastModified"
            sets += "creation_date_source = 'Manual edit (Android)'"
        }
    }
    edits.sourcePageUrl?.let { sets += "source_page_url = ${bind(JsonPrimitive(it.trim()))}" }
    edits.sourceImageUrl?.let { sets += "source_image_url = ${bind(JsonPrimitive(it.trim()))}" }
    edits.linkUrl?.let { raw ->
        val url = raw.trim()
        sets += "link_url = ${bind(JsonPrimitive(url))}"
        sets += "link_url_canonical = ${bind(JsonPrimitive(canonicalizeLinkUrl(url)))}"
    }
    var extra = currentExtra
    var extraTouched = false
    edits.pixvidUrl?.let { raw ->
        sets += "pixvid_url = ${bind(JsonPrimitive(raw.trim()))}"
        extra = syncImageHostUrl(extra, "pixvid", raw)
        extraTouched = true
    }
    edits.imgbbUrl?.let { raw ->
        sets += "imgbb_url = ${bind(JsonPrimitive(raw.trim()))}"
        extra = syncImageHostUrl(extra, "imgbb", raw)
        extraTouched = true
    }
    if (extraTouched) {
        sets += "extra_metadata = ${bind(JsonPrimitive(extra.toString()))}::jsonb"
    }
    require(sets.isNotEmpty()) { "No editable fields provided to update" }
    sets += "updated_at = now()"
    val trashClause = if (trashedOnly) "deleted_at is not null" else "deleted_at is null"
    val sql = "update public.media_items set ${sets.joinToString(", ")} " +
        "where id = \$1 and $trashClause returning id"
    return sql to params
}

/**
 * The optimistic copy the detail screen shows while the write runs —
 * the same normalization the SQL applies, so what the user sees
 * during the save is what Neon will hold after it. A failed write
 * reverts to the pre-edit item and names the failure.
 */
fun MediaItem.withEdits(edits: DetailEdits, zone: ZoneId = ZoneId.systemDefault()): MediaItem {
    var next = copy(
        pageTitle = edits.pageTitle?.trim() ?: pageTitle,
        description = edits.description?.trim() ?: description,
        tags = edits.tags?.let { normalizeEditTags(it) } ?: tags,
        creationDate = edits.creationDate?.let { parseEditCreationDate(it, zone).orEmpty() }
            ?: creationDate,
        creationDateSource = when {
            edits.creationDate == null -> creationDateSource
            edits.creationDate.isBlank() -> ""
            else -> "Manual edit (Android)"
        },
        sourcePageUrl = edits.sourcePageUrl?.trim() ?: sourcePageUrl,
        sourceImageUrl = edits.sourceImageUrl?.trim() ?: sourceImageUrl,
        linkUrl = edits.linkUrl?.trim() ?: linkUrl,
        linkUrlCanonical = edits.linkUrl?.let { canonicalizeLinkUrl(it.trim()) }
            ?: linkUrlCanonical,
        pixvidUrl = edits.pixvidUrl?.trim() ?: pixvidUrl,
        imgbbUrl = edits.imgbbUrl?.trim() ?: imgbbUrl,
    )
    edits.pixvidUrl?.let { next = next.copy(extra = syncImageHostUrl(next.extra, "pixvid", it)) }
    edits.imgbbUrl?.let { next = next.copy(extra = syncImageHostUrl(next.extra, "imgbb", it)) }
    return next
}
