// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import androidx.room.withTransaction
import app.cloudbridge.android.core.data.db.CloudBridgeDatabase
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Coil memory and disk cache keys used for hub images. The UI builds requests with these keys and the purge evicts
 * exactly these keys, so the two can never drift apart.
 */
object HubImageKeys {
    fun thumb(id: String): String = "thumb:$id"
    fun preview(id: String): String = "preview:$id"
    fun original(id: String): String = "original:$id"
    fun all(id: String): List<String> = listOf(thumb(id), preview(id), original(id))
}

/** Room side of a purge. Never touches the backup queue (`uploads`). */
interface PhotoRowStore {
    /** Deletes the assets, their list memberships and cached details, and drops them as album or month covers. */
    suspend fun deleteAssets(ids: Set<String>)

    /** Deletes every photo table (assets, lists, cursors, albums, months, details). */
    suspend fun deleteAllPhotoRows()

    /** True only if every photo table is empty (verifies a wipe, NEW-3). */
    suspend fun allPhotoTablesEmpty(): Boolean
}

/** Image and file caches side of a purge (Coil memory + disk, preview files, staged originals). */
interface PhotoCacheEvictor {
    fun removeImageKeys(keys: Set<String>)
    fun removeFiles(ids: Set<String>)
    fun clearAllPhotoCaches()
    fun clearMemory()
}

sealed interface PurgeEvent {
    data class Ids(val ids: Set<String>) : PurgeEvent
    data object All : PurgeEvent
}

/**
 * Ids purged during this process (review M2). Writes that complete after a purge (a preview download, a staged
 * original) check this set and delete what they wrote; the UI builds no image model for these ids.
 */
class PurgedIds {
    private val ids: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun addAll(values: Collection<String>) {
        ids.addAll(values)
    }

    operator fun contains(id: String): Boolean = id in ids
}

/** Removes revoked or vanished assets from every local store (docs/api-reference.md §5b, device obligations). */
class AssetPurger(
    private val rows: PhotoRowStore,
    private val caches: PhotoCacheEvictor,
    val purgedIds: PurgedIds = PurgedIds(),
) {
    private val _events = MutableSharedFlow<PurgeEvent>(extraBufferCapacity = 64)

    /** Lets screens drop viewer state (selection, playback) for purged ids. */
    val events: SharedFlow<PurgeEvent> = _events.asSharedFlow()

    suspend fun purge(ids: Collection<String>) {
        val set = ids.filter { it.isNotBlank() && it.length <= MAX_ID_LENGTH }.toSet()
        if (set.isEmpty()) return
        purgedIds.addAll(set)
        // Caches first: nothing may render the item again even if the database write fails.
        caches.removeImageKeys(set.flatMapTo(LinkedHashSet()) { HubImageKeys.all(it) })
        caches.removeFiles(set)
        rows.deleteAssets(set)
        _events.tryEmit(PurgeEvent.Ids(set))
    }

    suspend fun purgeAll() {
        caches.clearAllPhotoCaches()
        rows.deleteAllPhotoRows()
        _events.tryEmit(PurgeEvent.All)
    }

    fun clearMemory() = caches.clearMemory()

    /**
     * A thumb 404 may only mean "not indexed yet" (NEW-5): drop that one cached thumbnail, but don't treat the asset
     * as revoked. Only the revoked feed (or a 404 on detail, preview or original) does that.
     */
    fun evictThumb(id: String) {
        if (id.isNotBlank() && id.length <= MAX_ID_LENGTH) caches.removeImageKeys(setOf(HubImageKeys.thumb(id)))
    }

    companion object {
        const val MAX_ID_LENGTH = 128
    }
}

/**
 * Startup wipe (reviews H1 and NEW-3). It covers the 0.1.0 → 0.2.0 upgrade, a fresh install, and the next start after
 * unpairing. Until it has verifiably completed once:
 * - it deletes every photo Room table and every on-disk photo cache, including legacy URL-keyed ones;
 * - no revocation cursor is written and no content is shown;
 * - Coil's loader is not created.
 * It runs off the main thread while the UI shows the Checking state, and a failed attempt is retried on the next
 * start.
 */
object StartupWipe {
    /** Cache directories under `cacheDir`: current thumbnails, Coil's default (legacy URL-keyed), previews, shared. */
    val CACHE_DIRS = listOf("thumb_cache", "image_cache", "previews", "shared")

    /**
     * Returns true when the marker exists, either already or because this wipe verifiably succeeded. Returns false
     * if any table is left non-empty or any directory still exists; the marker is then not written.
     */
    suspend fun ensure(store: VisibilityStore, rows: PhotoRowStore, cacheDir: java.io.File): Boolean = guarded {
        if (store.wipeComplete()) return@guarded true
        rows.deleteAllPhotoRows()
        val tablesClear = rows.allPhotoTablesEmpty()
        val dirsGone = deleteCacheDirs(cacheDir)
        if (!tablesClear || !dirsGone) return@guarded false
        store.setLastRevokeSeq(null) // a cursor from before the wipe would skip revocations for re-fetched rows
        store.setWipeComplete()
        true
    }

    /**
     * Final review L3: after an in-app wipe (unpair, new hub), the marker is re-written only once the photo tables
     * are verified empty and every cache directory is verifiably gone.
     */
    suspend fun verifyInAppWipe(store: VisibilityStore, rows: PhotoRowStore, cacheDir: java.io.File): Boolean = guarded {
        if (!rows.allPhotoTablesEmpty() || !deleteCacheDirs(cacheDir)) return@guarded false
        store.setWipeComplete()
        true
    }

    /** Deletes every photo cache directory, including partial `*.part` downloads inside them; true if all are gone. */
    fun deleteCacheDirs(cacheDir: java.io.File): Boolean =
        CACHE_DIRS.map { java.io.File(cacheDir, it) }.all { dir -> dir.deleteRecursively() && !dir.exists() }

    /** Final review L1: any failure (I/O, DataStore, Room, security) counts as "not complete"; never a crash loop. */
    private inline fun guarded(block: () -> Boolean): Boolean = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }
}

class RoomPhotoRowStore(private val db: CloudBridgeDatabase) : PhotoRowStore {
    override suspend fun deleteAssets(ids: Set<String>) {
        db.withTransaction {
            // SQLite allows 999 bound variables per statement.
            // The statements and their order are PurgeSql.PER_ID (checked by PurgeCoverageInvariantTest).
            ids.chunked(500).forEach { chunk ->
                db.assetDao().deleteMembers(chunk)
                db.assetDao().deleteAssets(chunk)
                db.albumDao().dropCovers(chunk)
                db.monthDao().dropCovers(chunk)
                db.assetDetailDao().delete(chunk)
            }
        }
    }

    override suspend fun allPhotoTablesEmpty(): Boolean = db.assetDao().photoRowCount() == 0L

    override suspend fun deleteAllPhotoRows() {
        db.withTransaction {
            db.assetDao().deleteAllMembers()
            db.assetDao().deleteAllRemoteKeys()
            db.assetDao().deleteAllAssets()
            db.albumDao().clear()
            db.monthDao().clear()
            db.assetDetailDao().clear()
        }
        // Final review L4: with secure_delete the freed pages are zeroed; VACUUM rebuilds the file without them.
        CloudBridgeDatabase.vacuum(db)
    }
}
