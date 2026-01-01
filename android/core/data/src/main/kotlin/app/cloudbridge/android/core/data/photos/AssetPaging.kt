// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import androidx.paging.CombinedLoadStates
import androidx.paging.ExperimentalPagingApi
import androidx.paging.InvalidatingPagingSourceFactory
import androidx.paging.LoadState
import androidx.paging.LoadType
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.RemoteMediator
import androidx.room.withTransaction
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.db.CloudBridgeDatabase
import app.cloudbridge.android.core.data.db.ListMemberEntity
import app.cloudbridge.android.core.data.db.ListRemoteKeyEntity
import app.cloudbridge.android.core.network.AssetFilter
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.HubIds
import app.cloudbridge.android.core.network.model.AssetPage
import app.cloudbridge.android.core.network.model.AssetSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException

/** A Pager plus the handle that starts a new PagingSource generation (used by [PagingStall]). */
class AssetPager(
    val pager: Pager<Int, AssetEntity>,
    private val sources: InvalidatingPagingSourceFactory<Int, AssetEntity>,
    private val memory: KeyedRefreshPagingSource.AnchorMemory,
) {
    val flow get() = pager.flow
    fun invalidate() = sources.invalidate()

    /** The grid reports the photo at its top; new generations reload around it ([KeyedRefreshPagingSource]). */
    fun setVisible(item: AssetEntity?) {
        memory.visible = item
    }
}

/**
 * The grid's Pager: Room is the single source of truth, the hub fills it through [AssetRemoteMediator]. One factory
 * for production and the end-to-end paging tests (`AssetPagingEndToEndTest`), so both run exactly the same
 * configuration.
 */
object AssetPaging {
    @OptIn(ExperimentalPagingApi::class)
    fun pager(
        db: CloudBridgeDatabase,
        key: AssetListKey,
        store: AssetPageStore,
        fetch: suspend (request: PageRequest, limit: Int) -> AssetPage,
        beforeRefresh: suspend () -> Unit = {},
        beforeSave: suspend () -> Unit = {},
        afterSave: suspend (Set<String>) -> Unit = {},
        isPurged: (String) -> Boolean = { false },
        clock: () -> Long = System::currentTimeMillis,
        config: PagingConfig = config(),
    ): AssetPager {
        val memory = KeyedRefreshPagingSource.AnchorMemory()
        val sources = InvalidatingPagingSourceFactory {
            KeyedRefreshPagingSource(db.assetDao().pagingSource(key.value), memory) { item ->
                db.assetDao().positionOf(key.value, item.createdAtMs, item.id)
            }
        }
        val pager = Pager(
            config = config,
            remoteMediator = AssetRemoteMediator(
                listKey = key,
                store = store,
                fetch = fetch,
                clock = clock,
                beforeRefresh = beforeRefresh,
                beforeSave = beforeSave,
                afterSave = afterSave,
                isPurged = isPurged,
            ),
            pagingSourceFactory = sources,
        )
        return AssetPager(pager, sources, memory)
    }

    /**
     * Grid configuration (reasoning in docs/GALLERY_PAGING.md):
     * - `pageSize` 200: one Room query per 200 rows (~50 rows of 4 columns), cheap enough for a 120 Hz frame budget
     *   because it runs on Room's executor, never on the main thread.
     * - `prefetchDistance` 400: Paging asks for more (Room first, then the hub) while ~12 screens of the Fold's
     *   inner display are still ahead (≈ 2 s of the fastest fling), so a continuous fling doesn't reach the end of
     *   loaded data while one hub round trip (≤ 500 items, [AssetRemoteMediator.APPEND_PAGE_SIZE]) is in flight.
     * - `initialLoadSize` 1000: a new generation (one per saved page or purge) loads ±500 rows around the item in
     *   view ([KeyedRefreshPagingSource]). It must exceed 2 × prefetchDistance: a generation's first hint places the
     *   user mid-window, and with less than prefetchDistance on either side every generation would prefetch towards
     *   the edge, save a page, start the next generation and so on (a runaway chain that, on a timeline jump, pulled
     *   in every newer page; test `anchoredList_startsAtTheAnchor_andScrollsContinuouslyToBothEnds`).
     * - `maxSize` 3000: at most ~3000 entities (≈ 1-2 MB of Kotlin objects) stay in memory however far one scrolls;
     *   dropped pages become placeholders and are re-read from Room (not the hub) when scrolling back. Must be
     *   ≥ pageSize + 2 × prefetch.
     * - Placeholders ON — second root cause of the grid jumping: Room's LimitOffsetPagingSource takes the refresh key
     *   of a new generation (one per saved page or purge) as an ABSOLUTE row offset, but without placeholders Paging
     *   reports positions relative to the first loaded page. As soon as pages were dropped (maxSize) or a generation
     *   started deep, every arriving page re-loaded a window somewhere else and the grid jumped back ("stayed at Jul
     *   2026 across 4 rounds of flings"). With placeholders the positions are absolute and the list size is the local
     *   mirror's row count; unloaded cells render as empty tiles.
     * - No `jumpThreshold`: deep jumps go through the timeline (a new anchored list), never through a scroll into
     *   placeholders, and generations reload around the photo in view.
     */
    fun config(): PagingConfig = PagingConfig(
        pageSize = 200,
        prefetchDistance = 400,
        initialLoadSize = 1_000,
        enablePlaceholders = true,
        maxSize = 3_000,
    )
}

/**
 * Room's LimitOffsetPagingSource reloads a new generation around the previous generation's anchor POSITION. Rows
 * inserted above it (a timeline PREPEND page) or deleted above it (a revocation purge) shift every position, so the
 * reload would centre on other photos: the visible ones could fall outside the window (the grid jumps), and a
 * window shifted towards the top re-requested PREPEND again and again. This wrapper remembers the ITEM at the anchor
 * and reloads around that item's current offset (one indexed COUNT). Jumps into placeholders (no loaded item at the
 * anchor) keep Room's absolute offset.
 */
class KeyedRefreshPagingSource(
    private val delegate: PagingSource<Int, AssetEntity>,
    /** Shared by the successive sources of one Pager: the last item known to be in view. */
    private val memory: AnchorMemory,
    private val positionOf: suspend (AssetEntity) -> Int,
) : PagingSource<Int, AssetEntity>() {

    /** The item in view and the position it had then. */
    class Anchor(val item: AssetEntity, val position: Int)

    /**
     * A generation replaced before the grid sent it any access hint (one page saved right after another) hands
     * over a state without an anchor; Room would then reload from offset 0, at the top, which on a timeline jump
     * requested every newer page in turn. The last anchor seen is kept here instead.
     */
    class AnchorMemory {
        @Volatile var last: Anchor? = null

        /**
         * The photo at the top of the grid, reported by the grid itself (LazyGrid tracks it by key). Preferred over
         * Paging's anchor position, which can be a stale index re-sent into a new generation before the grid has
         * re-composed: after rows were inserted above, that index names a newer photo, and each PREPEND page would
         * then centre the next generation higher and request another (a runaway chain to the top).
         */
        @Volatile var visible: AssetEntity? = null
            set(value) {
                // Until this Pager's first page has loaded, the grid still shows the PREVIOUS list (another key or a
                // restarted list) and reports its photos: never let one seed the first load (review M1, 0.4.1).
                if (firstLoadDone) field = value
            }

        /** Set once the Pager's first REFRESH has loaded; before that [visible] reports are ignored. */
        @Volatile var firstLoadDone: Boolean = false
    }

    @Volatile private var anchor: AssetEntity? = null

    init {
        delegate.registerInvalidatedCallback { invalidate() }
        registerInvalidatedCallback { delegate.invalidate() }
    }

    override val jumpingSupported: Boolean get() = delegate.jumpingSupported

    override fun getRefreshKey(state: PagingState<Int, AssetEntity>): Int? {
        val position = state.anchorPosition
        val fresh = position?.let { p -> state.closestItemToPosition(p)?.let { Anchor(it, p) } }
        if (fresh != null) memory.last = fresh
        anchor = memory.visible ?: fresh?.item ?: memory.last?.item
        return delegate.getRefreshKey(state) ?: memory.last?.position
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, AssetEntity> {
        // Paging skips getRefreshKey when the previous generation was replaced before it loaded anything (pages saved
        // in quick succession) and would load from offset 0: the shared memory still knows the photo in view.
        val item = anchor ?: memory.visible ?: memory.last?.item
        if (params is LoadParams.Refresh && item != null) {
            anchor = null
            val key = maxOf(0, positionOf(item) - params.loadSize / 2)
            return delegate.load(LoadParams.Refresh(key, params.loadSize, params.placeholdersEnabled)).also(::markFirstLoad)
        }
        return delegate.load(params).also { if (params is LoadParams.Refresh) markFirstLoad(it) }
    }

    private fun markFirstLoad(result: LoadResult<Int, AssetEntity>) {
        if (result is LoadResult.Page) memory.firstLoadDone = true
    }
}

/**
 * Root-cause fix for the frozen grid: Paging's RemoteMediatorAccessor keeps a boundary request "pending" for the
 * whole duration of [RemoteMediator.load] and clears it when load returns. Our load writes the page to Room before
 * returning, so Room invalidates the PagingSource; when the new generation's initial load already reaches the end
 * of the local rows it requests APPEND, and if load hasn't returned yet that request is merged into the pending one
 * and then cleared with it. No later event re-requests APPEND in that generation: the grid is stuck at the end with no
 * further hub request (on-device session A). The window was widened by a network call (the revocation sync) made
 * after the write; that call now runs before the write ([AssetRemoteMediator] `beforeSave`), and this watchdog closes
 * whatever remains of the window: when the presented state says "local rows exhausted, hub has more, nothing is
 * loading" for [quietMs], it starts a new generation, whose initial load requests the boundary again.
 */
object PagingStall {
    /** The boundary that is stuck, or null. */
    fun stalled(s: CombinedLoadStates): LoadType? {
        val m = s.mediator ?: return null
        if (s.refresh is LoadState.Loading || s.source.refresh is LoadState.Loading || m.refresh is LoadState.Loading) return null
        if (s.source.append is LoadState.Loading || s.source.prepend is LoadState.Loading) return null
        if (m.append is LoadState.NotLoading && !m.append.endOfPaginationReached && s.source.append.endOfPaginationReached) {
            return LoadType.APPEND
        }
        if (m.prepend is LoadState.NotLoading && !m.prepend.endOfPaginationReached && s.source.prepend.endOfPaginationReached) {
            return LoadType.PREPEND
        }
        return null
    }

    /** Collect for as long as the list is shown (the grid does it in a LaunchedEffect). */
    suspend fun watch(states: Flow<CombinedLoadStates>, quietMs: Long = QUIET_MS, invalidate: () -> Unit) {
        states.map { stalled(it) }.distinctUntilChanged().collectLatest { stuck ->
            if (stuck != null) {
                delay(quietMs)
                invalidate()
            }
        }
    }

    /** Longer than the normal gap between a mediator result and the next generation's first load state. */
    const val QUIET_MS = 300L
}

/**
 * Identifies one independently cached list: a filter, optionally scoped to an album, optionally anchored at an
 * instant for timeline navigation ([anchorMs]: the list starts with the newest item strictly older than it and grows
 * both ways).
 */
data class AssetListKey(val filter: AssetFilter, val albumId: String? = null, val anchorMs: Long? = null) {
    val value: String get() {
        val base = if (albumId == null) "filter:${filter.wire}" else "album:$albumId:${filter.wire}"
        return if (anchorMs == null) base else "$base@$anchorMs"
    }

    /** Row of `list_remote_keys` holding the newer-direction (PREPEND) cursor of an anchored list. */
    val prevValue: String get() = value + PREV_SUFFIX

    /** `start_at` for the hub (RFC 3339, UTC). */
    val startAt: String? get() = anchorMs?.let { Instant.ofEpochMilli(it).toString() }

    companion object {
        const val PREV_SUFFIX = "#prev"
        fun isAnchored(listKey: String): Boolean = '@' in listKey
    }
}

/** What the mediator asks the hub for. */
sealed interface PageRequest {
    /** REFRESH: the top of the list, or the items older than [startAt] for an anchored list. */
    data class Top(val startAt: String?) : PageRequest

    /** APPEND: the page after a `next_cursor`. */
    data class Older(val cursor: String) : PageRequest

    /** PREPEND: the items just newer than a `prev_cursor` (`after`). */
    data class Newer(val after: String) : PageRequest
}

/** One hub page translated into rows for Room. */
data class MappedPage(
    val listKey: String,
    val assets: List<AssetEntity>,
    val members: List<ListMemberEntity>,
    /** Older-direction cursor; null for a PREPEND page (which leaves it unchanged). */
    val remoteKey: ListRemoteKeyEntity?,
    /** Newer-direction cursor of an anchored list (row `<key>#prev`); null when not concerned. */
    val prevKey: ListRemoteKeyEntity? = null,
)

/** Pure mapping of the keyset page (`items`, `next_cursor`, `prev_cursor`) into database rows. */
object KeysetPageMapper {

    fun parseInstantMs(rfc3339: String): Long = try {
        Instant.parse(rfc3339).toEpochMilli()
    } catch (_: DateTimeParseException) {
        try {
            java.time.OffsetDateTime.parse(rfc3339).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            0L
        }
    }

    fun toEntity(s: AssetSummary): AssetEntity = AssetEntity(
        id = s.id,
        createdAt = s.createdAt,
        createdAtMs = parseInstantMs(s.createdAt),
        mediaType = s.mediaType,
        subtypes = s.subtypes.filterNot { it.contains(',') }.joinToString(","),
        width = s.width,
        height = s.height,
        durationS = s.durationS,
        favorite = s.favorite,
        hasThumb = s.hasThumb,
        originalCached = s.originalCached,
        hasLiveVideo = s.hasLiveVideo,
        playbackStyle = s.playbackStyle?.takeIf { STYLE.matches(it) },
        burstId = s.burstId?.takeIf { OPAQUE.matches(it) },
    )

    /** Accepted shapes of the optional viewer fields (docs/api-reference.md §5); anything else is dropped, never stored. */
    private val STYLE = Regex("[a-z][a-z_]{0,31}")
    private val OPAQUE = Regex("[A-Za-z0-9_.:-]{1,128}")

    fun map(listKey: AssetListKey, page: AssetPage, nowMs: Long, loadType: LoadType = LoadType.REFRESH): MappedPage {
        val key = listKey.value
        // Items with ids outside [A-Za-z0-9_-]{1,64} are dropped: they could never be fetched safely.
        val assets = page.items.filter { HubIds.isValid(it.id) }.map(::toEntity)
        val older = ListRemoteKeyEntity(key, page.nextCursor, endReached = page.nextCursor == null, refreshedAtMs = nowMs)
        val newer = ListRemoteKeyEntity(listKey.prevValue, page.prevCursor, endReached = page.prevCursor == null, refreshedAtMs = nowMs)
        return MappedPage(
            listKey = key,
            assets = assets,
            members = assets.map { ListMemberEntity(key, it.id) },
            remoteKey = if (loadType == LoadType.PREPEND) null else older,
            prevKey = when {
                listKey.anchorMs == null -> null
                loadType == LoadType.APPEND -> null
                else -> newer
            },
        )
    }
}

/** Persistence boundary of the mediator, so the paging logic is testable without Room. */
interface AssetPageStore {
    suspend fun remoteKey(listKey: String): ListRemoteKeyEntity?
    /** Stores a page atomically. `replace` drops the list's previous membership first (refresh). */
    suspend fun savePage(page: MappedPage, replace: Boolean)
}

class RoomAssetPageStore(private val db: CloudBridgeDatabase) : AssetPageStore {
    private val dao = db.assetDao()

    override suspend fun remoteKey(listKey: String): ListRemoteKeyEntity? = dao.remoteKey(listKey)

    override suspend fun savePage(page: MappedPage, replace: Boolean) {
        db.withTransaction {
            if (replace) {
                dao.clearList(page.listKey)
                dao.deleteRemoteKey(page.listKey + AssetListKey.PREV_SUFFIX)
                // Only one anchored (timeline) list is cached at a time: older jumps are dropped with their cursors.
                if (AssetListKey.isAnchored(page.listKey)) {
                    dao.clearAnchoredListsExcept(page.listKey)
                    dao.clearAnchoredKeysExcept(page.listKey, page.listKey + AssetListKey.PREV_SUFFIX)
                }
            }
            dao.upsertAssets(page.assets)
            dao.insertMembers(page.members)
            page.remoteKey?.let { key ->
                if (replace) {
                    dao.upsertRemoteKey(key)
                } else {
                    // Appends keep the refresh timestamp of the list.
                    val refreshedAt = dao.remoteKey(page.listKey)?.refreshedAtMs ?: key.refreshedAtMs
                    dao.upsertRemoteKey(key.copy(refreshedAtMs = refreshedAt))
                }
            }
            page.prevKey?.let { dao.upsertRemoteKey(it) }
            if (replace) dao.pruneOrphans()
        }
    }
}

/**
 * Paging 3 RemoteMediator over the hub's keyset cursors. Room is the single source of truth, so the grid keeps
 * working offline with whatever pages were cached. An anchored list ([AssetListKey.anchorMs]) also grows towards newer
 * items (PREPEND, `after` / `prev_cursor`).
 */
@OptIn(ExperimentalPagingApi::class)
class AssetRemoteMediator(
    private val listKey: AssetListKey,
    private val store: AssetPageStore,
    private val fetch: suspend (request: PageRequest, limit: Int) -> AssetPage,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTimeoutMs: Long = 15 * 60_000L,
    private val pageSize: Int = PAGE_SIZE,
    private val appendPageSize: Int = APPEND_PAGE_SIZE,
    /** §5b: runs before every REFRESH (revocation purge). Must not throw except for cancellation. */
    private val beforeRefresh: suspend () -> Unit = {},
    /**
     * §5b reviews M2 and NEW-4: runs after every fetched page and BEFORE it is written (revocation sync, a network
     * call). It must stay before the write: anything slow between the write and the end of [load] loses Paging's
     * boundary request (see [PagingStall]).
     */
    private val beforeSave: suspend () -> Unit = {},
    /**
     * NEW-4: runs after every saved page with the ids it stored, and must be local only (no network): it deletes any
     * id that was purged while the page was being written.
     */
    private val afterSave: suspend (Set<String>) -> Unit = {},
    /** NEW-4: ids purged in this session are dropped from fetched pages before they reach Room. */
    private val isPurged: (String) -> Boolean = { false },
) : RemoteMediator<Int, AssetEntity>() {

    override suspend fun initialize(): InitializeAction {
        val key = store.remoteKey(listKey.value)
        return if (key != null && clock() - key.refreshedAtMs < cacheTimeoutMs) {
            InitializeAction.SKIP_INITIAL_REFRESH
        } else {
            InitializeAction.LAUNCH_INITIAL_REFRESH
        }
    }

    override suspend fun load(loadType: LoadType, state: PagingState<Int, AssetEntity>): MediatorResult {
        val request: PageRequest = when (loadType) {
            LoadType.REFRESH -> PageRequest.Top(listKey.startAt)
            LoadType.PREPEND -> {
                if (listKey.anchorMs == null) return MediatorResult.Success(endOfPaginationReached = true)
                val key = store.remoteKey(listKey.prevValue) ?: return MediatorResult.Success(endOfPaginationReached = false)
                val after = key.nextCursor
                if (key.endReached || after == null) return MediatorResult.Success(endOfPaginationReached = true)
                PageRequest.Newer(after)
            }
            LoadType.APPEND -> {
                val key = store.remoteKey(listKey.value) ?: return MediatorResult.Success(endOfPaginationReached = false)
                val cursor = key.nextCursor
                if (key.endReached || cursor == null) return MediatorResult.Success(endOfPaginationReached = true)
                PageRequest.Older(cursor)
            }
        }
        return try {
            if (loadType == LoadType.REFRESH) beforeRefresh()
            val page = fetch(request, if (loadType == LoadType.APPEND) appendPageSize else pageSize)
            beforeSave()
            val kept = page.copy(items = page.items.filterNot { isPurged(it.id) })
            val mapped = KeysetPageMapper.map(listKey, kept, clock(), loadType)
            store.savePage(mapped, replace = loadType == LoadType.REFRESH)
            afterSave(mapped.assets.mapTo(LinkedHashSet()) { it.id })
            val end = when (loadType) {
                // A REFRESH reporting the end completes both directions, so an anchored list with newer items isn't.
                LoadType.REFRESH -> page.nextCursor == null && page.prevCursor == null
                LoadType.APPEND -> page.nextCursor == null
                LoadType.PREPEND -> page.prevCursor == null
            }
            MediatorResult.Success(endOfPaginationReached = end)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            MediatorResult.Error(e)
        } catch (e: HubHttpException) {
            MediatorResult.Error(e)
        } catch (e: IllegalStateException) {
            MediatorResult.Error(e)
        } catch (e: UnsupportedOperationException) {
            MediatorResult.Error(e)
        } catch (e: kotlinx.serialization.SerializationException) {
            MediatorResult.Error(e)
        }
    }

    companion object {
        /** REFRESH and PREPEND pages: small, so the first screen (or a jump) paints after one short round trip. */
        const val PAGE_SIZE = 200
        /** APPEND pages: the hub's maximum, so a fling needs few sequential round trips. */
        const val APPEND_PAGE_SIZE = 500
    }
}
