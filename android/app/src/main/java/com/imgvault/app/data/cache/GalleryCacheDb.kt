package com.imgvault.app.data.cache

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * One cached gallery row.
 *
 * The row is stored as a whole JSON blob, not one column per field: the
 * grid needs every field of [com.imgvault.app.data.model.MediaItem], and a
 * blob means a field added to the model is cached automatically instead of
 * silently dropped by a forgotten mapper column. [contentHash] is the
 * change detector — the sync compares it instead of re-reading the blob.
 */
@Entity(tableName = "gallery_items")
data class GalleryCacheEntity(
    @PrimaryKey val id: String,
    val contentHash: String,
    val json: String,
)

/** one row of the id+hash list the sync diffs against — no blob read */
data class CachedRowHash(
    val id: String,
    val contentHash: String,
)

@Dao
interface GalleryCacheDao {
    /** the grid's source of truth: every cached row, as it changes */
    @Query("SELECT * FROM gallery_items")
    fun observeAll(): Flow<List<GalleryCacheEntity>>

    /** the whole id set with hashes — the sync diff reads this, not the blobs */
    @Query("SELECT id, contentHash FROM gallery_items")
    suspend fun idHashes(): List<CachedRowHash>

    @Upsert
    suspend fun upsertAll(items: List<GalleryCacheEntity>)

    @Query("DELETE FROM gallery_items WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("SELECT COUNT(*) FROM gallery_items")
    suspend fun count(): Int
}

@Database(entities = [GalleryCacheEntity::class], version = 1, exportSchema = false)
abstract class GalleryCacheDatabase : RoomDatabase() {
    abstract fun dao(): GalleryCacheDao
}
