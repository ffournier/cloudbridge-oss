// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import androidx.paging.PagingData
import androidx.room.withTransaction
import app.cloudbridge.android.core.data.HubSession
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetDetailEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.db.CloudBridgeDatabase
import app.cloudbridge.android.core.data.db.MonthEntity
import app.cloudbridge.android.core.data.visibility.PurgedIds
import app.cloudbridge.android.core.network.HubIds
import app.cloudbridge.android.core.network.HubJson
import app.cloudbridge.android.core.network.SearchQuery
import app.cloudbridge.android.core.network.VisibilityExpiredException
import app.cloudbridge.android.core.network.model.AssetDetail
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** What the photo grid needs from the library; lets the ViewModel be tested without Room. */
interface PhotoLibrary {
    fun pager(key: AssetListKey): Flow<PagingData<AssetEntity>>
    val albums: Flow<List<AlbumEntity>>
    val months: Flow<List<MonthEntity>>
    suspend fun refreshAlbums()
    suspend fun refreshMonths()
    /** Null while visibility is blocked, or for an id purged in this session: no image model may be built then. */
    fun thumbUrl(id: String): String?
    /** True if the asset is in the local mirror (used to drop a restored viewer selection, review L12). */
    suspend fun exists(id: String): Boolean
    /** Starts a new PagingSource generation for [key] (the grid's [PagingStall] watchdog). */
    fun invalidate(key: AssetListKey) {}
    /** The photo at the top of the grid for [key]; new generations reload around it ([KeyedRefreshPagingSource]). */
    fun setVisibleItem(key: AssetListKey, item: AssetEntity?) {}
}

class PhotosRepository(
    private val db: CloudBridgeDatabase,
    private val session: HubSession,
    /** §5b: true while cached content must not be shown. Defense in depth behind the UI gate. */
    private val visibilityBlocked: () -> Boolean = { false },
    /** §5b: revocation purge before every grid REFRESH. */
    private val beforeRefresh: suspend () -> Unit = {},
    /** §5b reviews M2 and NEW-4: after every fetched page, BEFORE it is written (revocation sync; network allowed). */
    private val beforeSave: suspend () -> Unit = {},
    /** NEW-4: after every saved page, with the saved ids. Local work only (see [AssetRemoteMediator]). */
    private val afterSave: suspend (Set<String>) -> Unit = {},
    private val purgedIds: PurgedIds = PurgedIds(),
    /** NEW-7: revocation sync after album and month metadata refreshes too (and after every search page). */
    private val afterMetadata: suspend () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) : PhotoLibrary, PhotoSearch {
    private val store = RoomAssetPageStore(db)
    private val pagers = java.util.concurrent.ConcurrentHashMap<AssetListKey, AssetPager>()

    override fun pager(key: AssetListKey): Flow<PagingData<AssetEntity>> = AssetPaging.pager(
        db = db,
        key = key,
        store = store,
        fetch = { request, limit -> fetchPage(key, request, limit) },
        beforeRefresh = beforeRefresh,
        beforeSave = beforeSave,
        afterSave = afterSave,
        isPurged = { it in purgedIds },
    ).also { pagers[key] = it }.flow

    override fun invalidate(key: AssetListKey) {
        pagers[key]?.invalidate()
    }

    override fun setVisibleItem(key: AssetListKey, item: AssetEntity?) {
        pagers[key]?.setVisible(item)
    }

    private suspend fun fetchPage(key: AssetListKey, request: PageRequest, limit: Int) = session.requireApi().let { api ->
        when (request) {
            is PageRequest.Top -> if (request.startAt == null) {
                api.assets(null, limit, key.filter, albumId = key.albumId)
            } else {
                api.assetsAnchored(limit, key.filter, albumId = key.albumId, startAt = request.startAt)
            }
            is PageRequest.Older -> api.assets(request.cursor, limit, key.filter, albumId = key.albumId)
            is PageRequest.Newer -> api.assetsAnchored(limit, key.filter, albumId = key.albumId, after = request.after)
        }
    }

    override val albums: Flow<List<AlbumEntity>> = db.albumDao().observeAll()
    override val months: Flow<List<MonthEntity>> = db.monthDao().observeAll()

    override suspend fun refreshAlbums() {
        val albums = session.requireApi().albums().albums
        db.withTransaction {
            db.albumDao().clear()
            db.albumDao().insertAll(
                albums.filter { HubIds.isValid(it.id) }.mapIndexed { i, a ->
                    // A cover purged in this session is never re-stored.
                    AlbumEntity(
                        a.id, a.title, a.kind, a.parentId?.takeIf { HubIds.isValid(it) }, a.count,
                        a.coverId?.takeIf { HubIds.isValid(it) && it !in purgedIds }, i,
                        smartType = a.smartType?.takeIf { a.kind == "smart" && SMART_TYPE.matches(it) },
                    )
                },
            )
        }
        afterMetadata()
    }

    override suspend fun refreshMonths() {
        val months = session.requireApi().byMonth().months
        db.withTransaction {
            db.monthDao().clear()
            db.monthDao().insertAll(months.map { MonthEntity(it.year, it.month, it.count, it.coverId?.takeIf { c -> c !in purgedIds }) })
        }
        afterMetadata()
    }

    /** The hub's detail for [id]; every successful answer also refreshes the offline copy (Room v2). */
    suspend fun detail(id: String): AssetDetail {
        if (visibilityBlocked()) throw VisibilityExpiredException()
        val detail = session.requireApi().asset(id)
        remember(detail)
        return detail
    }

    /**
     * Info panel data: live from the hub, or the offline copy when the hub can't be reached. Never served while
     * visibility is blocked or for an id purged in this session. A 404/423 is not masked by the cache: it is rethrown
     * (the interceptor has already purged the id, or blocked content).
     */
    suspend fun info(id: String): AssetInfo {
        if (visibilityBlocked() || id in purgedIds) throw VisibilityExpiredException()
        return try {
            AssetInfo(detail(id), offline = false, fetchedAtMs = clock())
        } catch (e: java.io.IOException) {
            cachedInfo(id) ?: throw e
        } catch (e: IllegalStateException) { // not paired / no API
            cachedInfo(id) ?: throw e
        }
    }

    private suspend fun cachedInfo(id: String): AssetInfo? {
        if (visibilityBlocked() || id in purgedIds) return null
        val row = db.assetDetailDao().get(id) ?: return null
        val detail = runCatching { HubJson.decodeFromString(AssetDetail.serializer(), row.json) }.getOrNull() ?: return null
        return AssetInfo(detail, offline = true, fetchedAtMs = row.fetchedAtMs)
    }

    private suspend fun remember(detail: AssetDetail) {
        val id = detail.id
        if (!HubIds.isValid(id) || id in purgedIds || visibilityBlocked()) return
        db.assetDetailDao().upsert(AssetDetailEntity(id, HubJson.encodeToString(AssetDetail.serializer(), detail), clock()))
        db.assetDetailDao().trim(MAX_CACHED_DETAILS)
        // Review M2 pattern: a purge that raced this write deletes the row again.
        if (id in purgedIds) db.assetDetailDao().delete(listOf(id))
    }

    /** Local albums for the info panel's "Albums" row, in the hub's order. */
    suspend fun albumsByIds(ids: List<String>): List<AlbumEntity> =
        if (ids.isEmpty() || visibilityBlocked()) emptyList() else ids.filter { HubIds.isValid(it) }.chunked(500).flatMap { db.albumDao().byIds(it) }

    override fun thumbUrl(id: String): String? =
        if (visibilityBlocked() || id in purgedIds) null else runCatching { session.api?.thumbUrl(id) }.getOrNull()

    fun originalUrl(id: String): String? =
        if (visibilityBlocked() || id in purgedIds) null else runCatching { session.api?.originalUrl(id) }.getOrNull()

    /** Streaming URL of the Live Photo video; null while blocked or for a purged id. */
    fun liveUrl(id: String): String? =
        if (visibilityBlocked() || id in purgedIds) null else runCatching { session.api?.liveUrl(id) }.getOrNull()

    override suspend fun exists(id: String): Boolean = id !in purgedIds && db.assetDao().exists(id)

    // --- §9 metadata search ---

    override suspend fun search(query: SearchQuery, cursor: String?, limit: Int): SearchPage {
        if (visibilityBlocked()) throw VisibilityExpiredException()
        val page = session.requireApi().search(query, cursor, limit)
        val items = page.items.filter { HubIds.isValid(it.id) && it.id !in purgedIds }.map(KeysetPageMapper::toEntity)
        // Results never go to Room: they live only in the search screen's memory, which drops them on any purge.
        afterMetadata()
        return SearchPage(items.filterNot { it.id in purgedIds }, page.nextCursor)
    }

    override suspend fun suggestions(): SearchSuggestions {
        if (visibilityBlocked()) return SearchSuggestions()
        val albums = db.albumDao().observeAll().first()
        val details = db.assetDetailDao().recentJson(SUGGESTION_SAMPLE).mapNotNull {
            runCatching { HubJson.decodeFromString(AssetDetail.serializer(), it) }.getOrNull()
        }
        val years = db.monthDao().observeAll().first().map { it.year }
        return SearchSuggestions.from(details, albums, years)
    }

    private companion object {
        /** Offline details kept for the info panel; older ones are dropped. */
        const val MAX_CACHED_DETAILS = 2_000
        const val SUGGESTION_SAMPLE = 2_000
        val SMART_TYPE = Regex("[a-z][a-z_]{0,31}")
    }
}

/** Info panel data: the detail, and whether it came from the offline copy (and when it was fetched). */
data class AssetInfo(val detail: AssetDetail, val offline: Boolean, val fetchedAtMs: Long)
