// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.db

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AssetDao {
    @Query(
        """SELECT a.* FROM assets a INNER JOIN list_members m ON m.asset_id = a.id
           WHERE m.list_key = :listKey ORDER BY a.created_at_ms DESC, a.id DESC""",
    )
    fun pagingSource(listKey: String): PagingSource<Int, AssetEntity>

    /** Current row offset, in [pagingSource]'s order, of the item ([createdAtMs], [id]) (or where it would be). */
    @Query(
        """SELECT COUNT(*) FROM assets a INNER JOIN list_members m ON m.asset_id = a.id
           WHERE m.list_key = :listKey AND (a.created_at_ms > :createdAtMs OR (a.created_at_ms = :createdAtMs AND a.id > :id))""",
    )
    suspend fun positionOf(listKey: String, createdAtMs: Long, id: String): Int

    @Upsert
    suspend fun upsertAssets(assets: List<AssetEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMembers(members: List<ListMemberEntity>)

    @Query("DELETE FROM list_members WHERE list_key = :listKey")
    suspend fun clearList(listKey: String)

    @Query("DELETE FROM assets WHERE id NOT IN (SELECT asset_id FROM list_members)")
    suspend fun pruneOrphans()

    @Query("SELECT * FROM list_remote_keys WHERE list_key = :listKey")
    suspend fun remoteKey(listKey: String): ListRemoteKeyEntity?

    @Upsert
    suspend fun upsertRemoteKey(key: ListRemoteKeyEntity)

    @Query("DELETE FROM list_remote_keys WHERE list_key = :listKey")
    suspend fun deleteRemoteKey(listKey: String)

    /** Timeline navigation: anchored lists (`…@<ms>`) other than [keep] are dropped (one jump is cached at a time). */
    @Query("DELETE FROM list_members WHERE list_key LIKE '%@%' AND list_key != :keep")
    suspend fun clearAnchoredListsExcept(keep: String)

    @Query("DELETE FROM list_remote_keys WHERE list_key LIKE '%@%' AND list_key != :keep AND list_key != :keepPrev")
    suspend fun clearAnchoredKeysExcept(keep: String, keepPrev: String)

    @Query("SELECT COUNT(*) FROM assets")
    fun observeCachedCount(): Flow<Long>

    // --- §5b purge ---

    @Query("SELECT EXISTS(SELECT 1 FROM assets WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    /** Rows across every photo table (used to verify the startup wipe). */
    @Query(PurgeSql.PHOTO_ROW_COUNT)
    suspend fun photoRowCount(): Long

    @Query(PurgeSql.DELETE_ASSETS)
    suspend fun deleteAssets(ids: List<String>)

    @Query(PurgeSql.DELETE_MEMBERS)
    suspend fun deleteMembers(ids: List<String>)

    @Query(PurgeSql.CLEAR_ASSETS)
    suspend fun deleteAllAssets()

    @Query(PurgeSql.CLEAR_MEMBERS)
    suspend fun deleteAllMembers()

    @Query(PurgeSql.CLEAR_REMOTE_KEYS)
    suspend fun deleteAllRemoteKeys()
}

@Dao
interface AlbumDao {
    @Query("SELECT * FROM albums ORDER BY position")
    fun observeAll(): Flow<List<AlbumEntity>>

    @Query("SELECT * FROM albums WHERE id IN (:ids) ORDER BY position")
    suspend fun byIds(ids: List<String>): List<AlbumEntity>

    @Query(PurgeSql.CLEAR_ALBUMS)
    suspend fun clear()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(albums: List<AlbumEntity>)

    @Query(PurgeSql.DROP_ALBUM_COVERS)
    suspend fun dropCovers(ids: List<String>)
}

@Dao
interface MonthDao {
    @Query("SELECT * FROM months ORDER BY year DESC, month DESC")
    fun observeAll(): Flow<List<MonthEntity>>

    @Query(PurgeSql.CLEAR_MONTHS)
    suspend fun clear()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(months: List<MonthEntity>)

    @Query(PurgeSql.DROP_MONTH_COVERS)
    suspend fun dropCovers(ids: List<String>)
}

/** Room v2: offline copy of the asset detail for the info panel. */
@Dao
interface AssetDetailDao {
    @Query("SELECT * FROM asset_details WHERE asset_id = :id")
    suspend fun get(id: String): AssetDetailEntity?

    @Upsert
    suspend fun upsert(detail: AssetDetailEntity)

    /** The most recently fetched details (search suggestions are built from them, on the phone). */
    @Query("SELECT json FROM asset_details ORDER BY fetched_at_ms DESC LIMIT :limit")
    suspend fun recentJson(limit: Int): List<String>

    /** Keeps the most recently fetched [keep] details (the cache is bounded). */
    @Query(
        """DELETE FROM asset_details WHERE asset_id NOT IN
           (SELECT asset_id FROM asset_details ORDER BY fetched_at_ms DESC LIMIT :keep)""",
    )
    suspend fun trim(keep: Int)

    @Query(PurgeSql.DELETE_DETAILS)
    suspend fun delete(ids: List<String>)

    @Query(PurgeSql.CLEAR_DETAILS)
    suspend fun clear()
}

data class StateCount(val state: UploadState, val count: Long)

data class MediaTypeCount(@androidx.room.ColumnInfo(name = "media_type") val mediaType: String, val count: Long)

@Dao
interface UploadDao {
    /** Returns row ids; `-1` for rows that already existed (same content URI). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(items: List<UploadEntity>): List<Long>

    @Update
    suspend fun update(item: UploadEntity)

    @Query("SELECT * FROM uploads WHERE id = :id")
    suspend fun get(id: Long): UploadEntity?

    /** Claimable rows only: rows in `uploading` are owned by the run that claimed them. */
    @Query(
        """SELECT * FROM uploads WHERE state IN ('discovered','queued','retrying')
           AND next_attempt_at_ms <= :now ORDER BY captured_at_ms ASC LIMIT :limit""",
    )
    suspend fun readyBatch(now: Long, limit: Int): List<UploadEntity>

    /** Atomic claim: returns 1 only for the single run that moved the row to `uploading`. */
    @Query(
        """UPDATE uploads SET state = 'uploading', updated_at_ms = :now
           WHERE id = :id AND state IN ('discovered','queued','retrying')""",
    )
    suspend fun claim(id: Long, now: Long): Int

    @Query("SELECT MIN(next_attempt_at_ms) FROM uploads WHERE state IN ('discovered','queued','retrying')")
    suspend fun earliestPendingAttempt(): Long?

    /**
     * Rows left in `uploading` by a run that died (the engine refreshes `updated_at_ms` after every chunk, so a live
     * run is never older than the cutoff).
     */
    @Query("UPDATE uploads SET state = 'queued' WHERE state = 'uploading' AND updated_at_ms < :cutoff")
    suspend fun recoverStale(cutoff: Long): Int

    @Query(
        """SELECT id, content_uri, modified_at_ms, generation FROM uploads
           WHERE state IN ('discovered','queued','retrying','failed')""",
    )
    suspend fun pendingFingerprints(): List<UploadFingerprint>

    /** The file changed since discovery: forget the hash and restart the upload. */
    @Query(
        """UPDATE uploads SET sha256 = NULL, upload_id = NULL, received_bytes = 0, modified_at_ms = :modifiedAt,
           generation = :generation, size_bytes = :size, updated_at_ms = :now
           WHERE id = :id AND state IN ('discovered','queued','retrying','failed')""",
    )
    suspend fun markChanged(id: Long, modifiedAt: Long, generation: Long?, size: Long, now: Long): Int

    @Query(
        """SELECT * FROM uploads WHERE upload_id IS NOT NULL
           AND state IN ('uploaded','integrity_verified','import_queued','importing','imported')""",
    )
    suspend fun awaitingHub(): List<UploadEntity>

    @Query("SELECT state, COUNT(*) AS count FROM uploads GROUP BY state")
    fun observeStateCounts(): Flow<List<StateCount>>

    @Query("SELECT media_type, COUNT(*) AS count FROM uploads WHERE state = 'asset_confirmed' GROUP BY media_type")
    fun observeConfirmedByType(): Flow<List<MediaTypeCount>>

    @Query("SELECT MAX(confirmed_at_ms) FROM uploads")
    fun observeLastConfirmedAt(): Flow<Long?>

    /** Bytes still to send for rows not yet on the hub (a partly sent file counts only its remainder). */
    @Query(
        """SELECT COALESCE(SUM(MAX(size_bytes - received_bytes, 0)), 0) FROM uploads
           WHERE state IN ('discovered','queued','uploading','retrying')""",
    )
    fun observeBytesRemaining(): Flow<Long>

    @Query("SELECT COUNT(*) FROM uploads WHERE state IN ('discovered','queued','retrying') AND next_attempt_at_ms <= :now")
    suspend fun readyCount(now: Long): Int

    @Query("SELECT * FROM uploads WHERE state = 'uploading' ORDER BY updated_at_ms DESC LIMIT 1")
    fun observeActive(): Flow<UploadEntity?>

    @Query("SELECT * FROM uploads WHERE state = 'failed' ORDER BY updated_at_ms DESC LIMIT 200")
    fun observeFailed(): Flow<List<UploadEntity>>

    @Query(
        """UPDATE uploads SET state = 'queued', attempts = 0, next_attempt_at_ms = 0, error = NULL,
           upload_id = CASE WHEN error = 'sha256_mismatch' THEN NULL ELSE upload_id END,
           sha256 = CASE WHEN error = 'sha256_mismatch' THEN NULL ELSE sha256 END,
           updated_at_ms = :now WHERE state = 'failed'""",
    )
    suspend fun retryAllFailed(now: Long): Int

    @Query(
        """UPDATE uploads SET state = 'queued', attempts = 0, next_attempt_at_ms = 0, error = NULL,
           upload_id = CASE WHEN error = 'sha256_mismatch' THEN NULL ELSE upload_id END,
           sha256 = CASE WHEN error = 'sha256_mismatch' THEN NULL ELSE sha256 END,
           updated_at_ms = :now WHERE id = :id AND state = 'failed'""",
    )
    suspend fun retry(id: Long, now: Long): Int
}
