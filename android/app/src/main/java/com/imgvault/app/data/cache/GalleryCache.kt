package com.imgvault.app.data.cache

import android.content.Context
import android.util.Log
import androidx.room.Room
import com.imgvault.app.data.model.MediaItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The gallery's local cache — the grid's source of truth.
 *
 * Google Photos rule: the feed lives ON the phone. The grid observes this
 * cache, so opening the app, switching back from recents, or returning
 * from Settings or any other view shows the rows that are already there —
 * instantly, with no network round trip. A background sync only applies
 * the delta (new rows in, changed rows updated, gone rows out), so the
 * grid never blanks and never re-resolves the tiles it already drew.
 */
class GalleryCache(context: Context) {
    private val db = Room.databaseBuilder(
        context.applicationContext,
        GalleryCacheDatabase::class.java,
        "imgvault-gallery.db",
    ).build()
    private val dao = db.dao()

    /** every cached row, re-emitted whenever the cache changes */
    fun observeAll(): Flow<List<MediaItem>> = dao.observeAll().map { entities ->
        entities.mapNotNull { entity ->
            runCatching { entity.toMediaItem() }.onFailure {
                Log.w("ImgVault", "gallery cache: dropping undecodable row ${entity.id}: ${it.message}")
            }.getOrNull()
        }
    }

    suspend fun count(): Int = dao.count()

    /**
     * Apply a fresh Neon fetch: upsert what is new or changed, delete what
     * the fetch no longer lists. Returns what changed, for the log.
     */
    suspend fun applyFresh(fresh: List<MediaItem>): GallerySyncOutcome {
        val diff = diffGallery(
            dao.idHashes().associate { it.id to it.contentHash },
            fresh,
        )
        if (diff.upsert.isNotEmpty()) {
            dao.upsertAll(diff.upsert.map { it.toCacheEntity() })
        }
        if (diff.deleteIds.isNotEmpty()) {
            dao.deleteByIds(diff.deleteIds)
        }
        return GallerySyncOutcome(
            inserted = diff.inserted.size,
            updated = diff.updated.size,
            deleted = diff.deleteIds.size,
        )
    }
}
