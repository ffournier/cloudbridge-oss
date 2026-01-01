// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import app.cloudbridge.android.core.data.db.AlbumEntity
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.db.MonthEntity
import app.cloudbridge.android.core.data.photos.AssetListKey
import app.cloudbridge.android.core.data.photos.PhotoLibrary
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import app.cloudbridge.android.core.data.visibility.RevocationState
import app.cloudbridge.android.core.data.visibility.VisibilityStatus
import app.cloudbridge.android.core.network.AssetFilter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

sealed interface GridItem {
    val key: String

    data class Header(val year: Int, val month: Int) : GridItem {
        override val key: String get() = "h-$year-$month"
    }

    data class Photo(val asset: AssetEntity) : GridItem {
        override val key: String get() = asset.id
    }
}

/** Month bucket of an asset in the device time zone, used for section headers. */
internal fun AssetEntity.yearMonth(zone: ZoneId = ZoneId.systemDefault()): Pair<Int, Int> {
    val d = Instant.ofEpochMilli(createdAtMs).atZone(zone)
    return d.year to d.monthValue
}

/**
 * Inserts a month header before the first photo of every month. Separators only see loaded neighbours: at a page
 * boundary Paging calls this with both items once they are loaded, so a month spanning pages gets exactly one header,
 * and with placeholders an unloaded neighbour yields no header until it loads (covered by MonthHeadersTest).
 */
internal fun PagingData<AssetEntity>.withMonthHeaders(zone: ZoneId = ZoneId.systemDefault()): PagingData<GridItem> =
    map { GridItem.Photo(it) as GridItem }
        .insertSeparators { before, after ->
            val a = (after as? GridItem.Photo)?.asset ?: return@insertSeparators null
            val b = (before as? GridItem.Photo)?.asset
            val ym = a.yearMonth(zone)
            if (b == null || b.yearMonth(zone) != ym) GridItem.Header(ym.first, ym.second) else null
        }

/** What the Photos destination may render (docs/api-reference.md §5b). Only [Allowed] shows any library content. */
sealed interface PhotosAccess {
    /** Loading the persisted state, or the first revocation sync of this verification is still running. */
    data object Checking : PhotosAccess

    /** Visibility can't be verified. [reverifying] after a relaxing change, until the next connector sweep. */
    data class Expired(val lastVerifiedAtMs: Long?, val reverifying: Boolean = false) : PhotosAccess

    /** Verified, but removed photos couldn't be confirmed (revocation sync failed or is behind the hub). */
    data class Unconfirmed(val lastVerifiedAtMs: Long?) : PhotosAccess

    /** The startup wipe failed repeatedly (final review L2): old data couldn't be cleared. */
    data object WipeFailed : PhotosAccess

    data object Allowed : PhotosAccess
}

internal fun VisibilityStatus.toAccess(): PhotosAccess = when {
    wipeFailed -> PhotosAccess.WipeFailed
    !loaded -> PhotosAccess.Checking
    expired -> PhotosAccess.Expired(lastVerifiedAtMs, reverifying)
    revocations == RevocationState.PENDING -> PhotosAccess.Checking
    revocations == RevocationState.FAILED -> PhotosAccess.Unconfirmed(lastVerifiedAtMs)
    else -> PhotosAccess.Allowed
}

class PhotosViewModel(
    private val savedState: SavedStateHandle,
    private val library: PhotoLibrary,
    gridColumns: Flow<Int>,
    private val saveColumns: suspend (Int) -> Unit,
    visibility: StateFlow<VisibilityStatus>,
    /** §5b purges; also handed to the screens this ViewModel hosts (search, selection). */
    val purges: Flow<PurgeEvent> = emptyFlow(),
    /** Synchronous gate evaluated against the clock right now (review H2). */
    private val isBlockedNow: () -> Boolean = { false },
    /** Forces the visibility state to re-evaluate (resume after deep sleep). */
    private val reevaluate: () -> Unit = {},
) : ViewModel() {

    val access: StateFlow<PhotosAccess> = visibility.map { it.toAccess() }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, visibility.value.toAccess())

    private val blocked: Flow<Boolean> = access.map { it !is PhotosAccess.Allowed }.distinctUntilChanged()

    val filter: StateFlow<AssetFilter> = savedState.getStateFlow(KEY_FILTER, AssetFilter.ALL.name)
        .map { runCatching { AssetFilter.valueOf(it) }.getOrDefault(AssetFilter.ALL) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AssetFilter.ALL)

    val albumId: StateFlow<String?> = savedState.getStateFlow<String?>(KEY_ALBUM, null)

    /** The asset open in the viewer; survives fold/unfold and process death. Cleared on expiry and on purge. */
    val selectedId: StateFlow<String?> = savedState.getStateFlow<String?>(KEY_SELECTED, null)

    val columns: StateFlow<Int> = gridColumns.stateIn(viewModelScope, SharingStarted.Eagerly, 4)

    /** Empty while blocked: album titles, counts and covers are library metadata. */
    val albums: StateFlow<List<AlbumEntity>> = combine(library.albums, blocked) { list, b -> if (b) emptyList() else list }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Empty while blocked, so no count of unverified assets is ever shown. */
    val months: StateFlow<Map<Pair<Int, Int>, Long>> = combine(library.months, blocked) { list: List<MonthEntity>, b ->
        if (b) emptyMap() else list.associate { (it.year to it.month) to it.count }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _refreshError = MutableStateFlow<String?>(null)
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    /**
     * Timeline jump: when set, the grid shows the list anchored at this instant (the
     * first instant after the chosen month, device time zone) and grows both ways from it. Survives process death.
     */
    val anchorMs: StateFlow<Long?> = savedState.getStateFlow<Long?>(KEY_ANCHOR, null)

    /** The list the grid shows. */
    val listKey: StateFlow<AssetListKey> = combine(filter, albumId, anchorMs) { f, a, t -> AssetListKey(f, a, t) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, AssetListKey(AssetFilter.ALL))

    private val resets = MutableStateFlow(0)

    /**
     * Bumped by [backToToday]: the grid gets a brand-new Pager for its list, which loads from the newest photo
     * instead of reloading around a far position (no scroll through thousands of placeholders, review M2).
     */
    val resetToken: StateFlow<Int> = resets.asStateFlow()

    /** Raw assets for the viewer pager. While blocked no pager over Room is even created. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val assets: Flow<PagingData<AssetEntity>> = combine(listKey, blocked, resets) { key, b, _ -> key to b }
        .flatMapLatest { (key, b) -> if (b) flowOf(PagingData.empty()) else library.pager(key) }
        .cachedIn(viewModelScope)

    /** Assets with month headers for the grid. */
    val gridItems: Flow<PagingData<GridItem>> = assets
        .map { paging -> paging.withMonthHeaders() }
        .cachedIn(viewModelScope)

    init {
        // Review L12: a selection restored from saved state must still exist locally (it may have been purged).
        selectedId.value?.let { restored ->
            viewModelScope.launch {
                if (!runCatching { library.exists(restored) }.getOrDefault(false)) select(null)
            }
        }
        viewModelScope.launch {
            blocked.collect { b ->
                if (b) select(null) else refreshMetadata()
            }
        }
        viewModelScope.launch {
            purges.collect { event ->
                val current = selectedId.value ?: return@collect
                if (event is PurgeEvent.All || (event is PurgeEvent.Ids && current in event.ids)) select(null)
            }
        }
    }

    fun refreshMetadata() {
        if (access.value !is PhotosAccess.Allowed) return
        viewModelScope.launch {
            _refreshError.value = null
            runCatching { library.refreshMonths() }.onFailure { _refreshError.value = it.message }
            runCatching { library.refreshAlbums() }.onFailure { _refreshError.value = it.message }
        }
    }

    fun setFilter(value: AssetFilter) {
        if (value.name != savedState.get<String>(KEY_FILTER)) savedState[KEY_ANCHOR] = null
        savedState[KEY_FILTER] = value.name
    }

    fun setAlbum(id: String?) {
        if (id != albumId.value) savedState[KEY_ANCHOR] = null
        savedState[KEY_ALBUM] = id
    }

    /** Shows [year]/[month] at the top of the grid, with continuous scrolling to older and newer photos. */
    fun jumpTo(year: Int, month: Int) {
        savedState[KEY_ANCHOR] = Timeline.anchorFor(year, month)
    }

    /** Back to the plain list starting with the newest photo. */
    fun clearJump() {
        savedState[KEY_ANCHOR] = null
    }

    /** The grid's "Today" button after a long scroll or a jump: clears any jump and restarts the list at the top. */
    fun backToToday() {
        savedState[KEY_ANCHOR] = null
        resets.value += 1
    }

    /** The grid's [PagingStall] watchdog found the list stuck: start a new PagingSource generation. */
    fun onPagingStalled() = library.invalidate(listKey.value)

    /** The grid reports the photo at its top, so reloads after each saved page keep it in view. */
    fun onVisibleItem(asset: AssetEntity?) = library.setVisibleItem(listKey.value, asset)

    fun select(id: String?) {
        savedState[KEY_SELECTED] = id
    }

    fun setColumns(value: Int) {
        viewModelScope.launch { saveColumns(value) }
    }

    /** Image model for a thumbnail; null while blocked (by the flow or by the clock right now). */
    fun thumbUrl(id: String): String? =
        if (access.value is PhotosAccess.Allowed && !isBlockedNow()) library.thumbUrl(id) else null

    /** Called on every resume: re-evaluates and answers synchronously whether content must be hidden now. */
    fun onResume(): Boolean {
        reevaluate()
        val now = isBlockedNow()
        if (now) select(null)
        return now
    }

    fun blockedNow(): Boolean = isBlockedNow()

    companion object {
        private const val KEY_FILTER = "filter"
        private const val KEY_ALBUM = "album"
        private const val KEY_SELECTED = "selected"
        private const val KEY_ANCHOR = "anchor"
        const val MIN_COLUMNS = 2
        const val MAX_COLUMNS = 8
    }
}
