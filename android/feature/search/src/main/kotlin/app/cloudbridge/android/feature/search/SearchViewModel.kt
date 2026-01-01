// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import app.cloudbridge.android.core.data.db.AssetEntity
import app.cloudbridge.android.core.data.photos.PhotoSearch
import app.cloudbridge.android.core.data.photos.SearchPagingSource
import app.cloudbridge.android.core.data.photos.SearchSuggestions
import app.cloudbridge.android.core.data.visibility.PurgeEvent
import app.cloudbridge.android.core.network.SearchQuery
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * What the user has asked for. Free text goes to the hub's term matcher (§9: camera, file, album, place, keyword,
 * year); the chips map to its structured parameters.
 */
data class SearchFilters(
    val text: String = "",
    /** `image` or `video`. */
    val mediaType: String? = null,
    val favorites: Boolean = false,
    val withLocation: Boolean = false,
    val year: Int? = null,
    val albumId: String? = null,
    val albumTitle: String? = null,
) {
    val isEmpty: Boolean get() = toQuery().isEmpty

    /** A year is the device-local calendar year, sent as an RFC 3339 `[from, to)` range in UTC. */
    fun toQuery(zone: ZoneId = ZoneId.systemDefault()): SearchQuery = SearchQuery(
        text = text,
        mediaType = mediaType,
        favoritesOnly = favorites,
        from = year?.let { rfc3339(LocalDate.of(it, 1, 1), zone) },
        to = year?.let { rfc3339(LocalDate.of(it + 1, 1, 1), zone) },
        albumId = albumId,
        hasLocation = withLocation,
    )

    /**
     * Adds a suggestion's term (a word, or a quoted phrase such as `"iPhone 15 Pro"`) unless the text already has it
     * (case-insensitive). Quoted phrases stay one term for the hub (§9).
     */
    fun withTerm(term: String): SearchFilters {
        val current = SearchSuggestions.terms(text)
        val add = SearchSuggestions.terms(term).filterNot { t -> current.any { it.equals(t, ignoreCase = true) } }
        return copy(text = (current + add).joinToString(" ").take(SearchQuery.MAX_TEXT))
    }

    private companion object {
        fun rfc3339(day: LocalDate, zone: ZoneId): String =
            DateTimeFormatter.ISO_INSTANT.format(day.atStartOfDay(zone).toInstant())
    }
}

/**
 * Metadata search. Results come straight from the hub and are paged in memory only; nothing is searched while
 * visibility is blocked (and what was shown is dropped), and a purge reloads the results without the purged ids.
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class SearchViewModel(
    private val search: PhotoSearch,
    blocked: Flow<Boolean>,
    purges: Flow<PurgeEvent> = emptyFlow(),
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    debounceMs: Long = 300,
) : ViewModel() {

    private val _filters = MutableStateFlow(SearchFilters())
    val filters: StateFlow<SearchFilters> = _filters.asStateFlow()

    private val _suggestions = MutableStateFlow(SearchSuggestions())
    val suggestions: StateFlow<SearchSuggestions> = _suggestions.asStateFlow()

    private val isBlocked: StateFlow<Boolean> = blocked.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** The query actually sent: null while blocked or empty. Typing is debounced. */
    val activeQuery: StateFlow<SearchQuery?> =
        combine(_filters.debounce(debounceMs), isBlocked) { f, b -> if (b) null else f.toQuery(zone()).takeUnless { it.isEmpty } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var source: SearchPagingSource? = null

    val results: Flow<PagingData<AssetEntity>> = activeQuery
        .flatMapLatest { q ->
            if (q == null) {
                flowOf(PagingData.empty())
            } else {
                Pager(PagingConfig(pageSize = PAGE_SIZE, initialLoadSize = PAGE_SIZE, enablePlaceholders = false, maxSize = 2_000)) {
                    SearchPagingSource(search, q).also { source = it }
                }.flow
            }
        }
        .cachedIn(viewModelScope)

    init {
        viewModelScope.launch {
            isBlocked.collect { b -> if (b) _suggestions.value = SearchSuggestions() else loadSuggestions() }
        }
        viewModelScope.launch {
            purges.collect { source?.invalidate() }
        }
    }

    private suspend fun loadSuggestions() {
        _suggestions.value = runCatching { search.suggestions() }.getOrDefault(SearchSuggestions())
    }

    fun setText(value: String) = update { it.copy(text = value.take(SearchQuery.MAX_TEXT)) }
    fun addTerm(term: String) = update { it.withTerm(term) }
    fun toggleMediaType(type: String) = update { it.copy(mediaType = if (it.mediaType == type) null else type) }
    fun toggleFavorites() = update { it.copy(favorites = !it.favorites) }
    fun toggleLocation() = update { it.copy(withLocation = !it.withLocation) }
    fun toggleYear(year: Int) = update { it.copy(year = if (it.year == year) null else year) }
    fun setAlbum(id: String?, title: String?) = update { it.copy(albumId = id, albumTitle = title?.takeIf { id != null }) }
    fun clear() = update { SearchFilters() }

    /** Retries after an error (e.g. the hub was unreachable). */
    fun retry() {
        source?.invalidate()
    }

    private inline fun update(change: (SearchFilters) -> SearchFilters) {
        _filters.value = change(_filters.value)
    }

    companion object {
        const val PAGE_SIZE = 120
    }
}
