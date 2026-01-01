// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.contacts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.modulekit.ModuleController
import app.cloudbridge.android.core.modulekit.ModuleErrors
import app.cloudbridge.android.core.modulekit.ModuleGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ContactsUiState(
    val query: String = "",
    val groupId: String? = null,
    val groups: List<ContactGroupDto> = emptyList(),
    /** Exactly what the hub returned for [loadedQuery] / [groupId]. */
    val items: List<ContactSummary> = emptyList(),
    val loadedQuery: String = "",
    val nextCursor: String? = null,
    val loading: Boolean = false,
    val openContactId: String? = null,
    val detail: ContactDetail? = null,
    val detailLoading: Boolean = false,
    val detailMissing: Boolean = false,
) {
    /** While a new search is in flight, the already loaded contacts are filtered on the phone for instant feedback. */
    val visible: List<ContactSummary> by lazy { if (query.trim() == loadedQuery) items else ContactsLogic.filter(items, query) }
    val sections: List<ContactSection> by lazy { ContactsLogic.sectionize(visible) }
    fun group(id: String): ContactGroupDto? = groups.firstOrNull { it.id == id }
}

/** Contacts state, in memory only (docs/modules/APPLE_MODULES.md §1.4). */
class ContactsViewModel(
    private val api: ContactsApi,
    private val searchDebounceMs: Long = 300L,
    refreshPollsMs: List<Long> = listOf(2_500L, 5_000L, 10_000L),
) : ViewModel() {
    private val _state = MutableStateFlow(ContactsUiState())
    val state: StateFlow<ContactsUiState> = _state.asStateFlow()

    val controller = ModuleController(
        api = api,
        scope = viewModelScope,
        loadData = ::loadAll,
        clearData = {
            _state.update { it.copy(groups = emptyList(), items = emptyList(), nextCursor = null, openContactId = null, detail = null) }
        },
        refreshPollsMs = refreshPollsMs,
    )
    val gate: StateFlow<ModuleGate> get() = controller.gate

    private var searchJob: Job? = null
    private var pageJob: Job? = null
    private var detailJob: Job? = null

    init {
        controller.load()
    }

    private suspend fun loadAll() {
        val groups = api.groups().groups
        _state.update { s -> s.copy(groups = groups, groupId = s.groupId?.takeIf { id -> groups.any { it.id == id } }) }
        loadFirstPage()
        // Keep an open contact current after a refresh (it may have changed or been deleted on the Mac).
        _state.value.openContactId?.let { loadDetail(it) }
    }

    private suspend fun loadFirstPage() {
        val s = _state.value
        val q = s.query.trim()
        _state.update { it.copy(loading = true) }
        try {
            val page = api.contacts(q.ifEmpty { null }, s.groupId, cursor = null)
            _state.update {
                if (it.query.trim() == q && it.groupId == s.groupId) it.copy(items = page.items, loadedQuery = q, nextCursor = page.nextCursor)
                else it
            }
        } finally {
            _state.update { it.copy(loading = false) }
        }
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query.take(ContactsApi.MAX_QUERY)) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(searchDebounceMs)
            pageJob?.cancel()
            controller.reloadData()
        }
    }

    fun setGroup(groupId: String?) {
        if (groupId == _state.value.groupId) return
        _state.update { it.copy(groupId = groupId, items = emptyList(), nextCursor = null) }
        pageJob?.cancel()
        viewModelScope.launch { controller.reloadData() }
    }

    fun loadMore() {
        val s = _state.value
        val cursor = s.nextCursor ?: return
        if (s.loading || pageJob?.isActive == true) return
        pageJob = viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            try {
                val page = api.contacts(s.loadedQuery.ifEmpty { null }, s.groupId, cursor)
                _state.update {
                    if (it.loadedQuery == s.loadedQuery && it.groupId == s.groupId) {
                        val seen = it.items.mapTo(HashSet()) { c -> c.id }
                        it.copy(items = it.items + page.items.filter { c -> c.id !in seen }, nextCursor = page.nextCursor)
                    } else it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (ModuleErrors.isModuleDisabled(e)) controller.load()
            } finally {
                _state.update { it.copy(loading = false) }
            }
        }
    }

    fun open(id: String?) {
        detailJob?.cancel()
        _state.update { it.copy(openContactId = id, detail = null, detailMissing = false, detailLoading = id != null) }
        if (id != null) detailJob = viewModelScope.launch { loadDetail(id) }
    }

    private suspend fun loadDetail(id: String) {
        _state.update { it.copy(detailLoading = true) }
        try {
            val d = api.contact(id)
            _state.update { if (it.openContactId == id) it.copy(detail = d, detailMissing = false) else it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            when {
                ModuleErrors.isModuleDisabled(e) -> controller.load()
                e is app.cloudbridge.android.core.network.HubHttpException && e.isNotFound ->
                    _state.update { if (it.openContactId == id) it.copy(detail = null, detailMissing = true) else it }
                else -> _state.update { if (it.openContactId == id) it.copy(detailMissing = true) else it }
            }
        } finally {
            _state.update { if (it.openContactId == id) it.copy(detailLoading = false) else it }
        }
    }

    fun retry() = controller.load()
    fun refresh() = controller.refresh()
}
