package com.imgvault.app.data.cache

import com.imgvault.app.data.model.MediaItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * The JSON the cache speaks: unknown keys are ignored on read, so a blob
 * written by a newer build still decodes after a downgrade instead of
 * taking the whole feed down with it.
 */
val GalleryJson: Json = Json { ignoreUnknownKeys = true }

/** the change detector: the SHA-256 of the row's canonical JSON */
fun contentHashOf(item: MediaItem): String {
    val bytes = GalleryJson.encodeToString(item).toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { it.toInt().and(0xff).toString(16).padStart(2, '0') }
}

fun MediaItem.toCacheEntity(): GalleryCacheEntity =
    GalleryCacheEntity(
        id = id,
        contentHash = contentHashOf(this),
        json = GalleryJson.encodeToString(this),
    )

fun GalleryCacheEntity.toMediaItem(): MediaItem =
    GalleryJson.decodeFromString(this.json)
