// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.reminders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.modulekit.ModuleController
import app.cloudbridge.android.core.modulekit.ModuleErrors
import app.cloudbridge.android.core.modulekit.ModuleGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.LocalDateTime
import java.time.ZoneId

enum class ReminderTab(val status: ReminderStatus) { OPEN(ReminderStatus.OPEN), COMPLETED(ReminderStatus.COMPLETED) }

/** A list selection: a real list, or every list ([ALL]). */
data class ListSelection(val listId: String?) {
    companion object {
        val ALL = ListSelection(null)
    }
}

data class RemindersUiState(
    val zone: ZoneId,
    val lists: List<ReminderListDto> = emptyList(),
    val selection: ListSelection? = null,
    val tab: ReminderTab = ReminderTab.OPEN,
    val items: List<ReminderDto> = emptyList(),
    val nextCursor: String? = null,
    val loadingItems: Boolean = false,
    val openReminderId: String? = null,
) {
    val totalOpen: Long get() = lists.sumOf { it.openCount }
    val selectedList: ReminderListDto? get() = selection?.listId?.let { id -> lists.firstOrNull { it.id == id } }
    val openReminder: ReminderDto? get() = openReminderId?.let { id -> items.firstOrNull { it.id == id } }
    fun list(id: String): ReminderListDto? = lists.firstOrNull { it.id == id }
}

/** Reminders state, in memory only (docs/modules/APPLE_MODULES.md §1.4). */
class RemindersViewModel(
    private val api: RemindersApi,
    private val clock: Clock = Clock.systemDefaultZone(),
    refreshPollsMs: List<Long> = listOf(2_500L, 5_000L, 10_000L),
) : ViewModel() {
    private val _state = MutableStateFlow(RemindersUiState(zone = clock.zone))
    val state: StateFlow<RemindersUiState> = _state.asStateFlow()

    val controller = ModuleController(
        api = api,
        scope = viewModelScope,
        loadData = ::loadAll,
        clearData = { _state.update { it.copy(lists = emptyList(), items = emptyList(), nextCursor = null, openReminderId = null) } },
        refreshPollsMs = refreshPollsMs,
    )
    val gate: StateFlow<ModuleGate> get() = controller.gate

    private var pageJob: Job? = null

    init {
        controller.load()
    }

    fun now(): LocalDateTime = LocalDateTime.now(clock)

    private suspend fun loadAll() {
        val lists = api.lists().lists
        _state.update { s ->
            // A selected list that disappeared on the Mac falls back to "All".
            val sel = s.selection?.takeIf { it.listId == null || lists.any { l -> l.id == it.listId } }
                ?: s.selection?.let { ListSelection.ALL }
            s.copy(lists = lists, selection = sel)
        }
        if (_state.value.selection != null) loadFirstPage()
    }

    private suspend fun loadFirstPage() {
        val s = _state.value
        val sel = s.selection ?: return
        _state.update { it.copy(loadingItems = true) }
        try {
            val page = api.items(sel.listId, s.tab.status, cursor = null)
            _state.update {
                if (it.selection == sel && it.tab == s.tab) {
                    it.copy(items = RemindersLogic.sort(page.items, it.zone), nextCursor = page.nextCursor)
                } else it
            }
        } finally {
            _state.update { it.copy(loadingItems = false) }
        }
    }

    fun loadMore() {
        val s = _state.value
        val sel = s.selection ?: return
        val cursor = s.nextCursor ?: return
        if (s.loadingItems || pageJob?.isActive == true) return
        pageJob = viewModelScope.launch {
            _state.update { it.copy(loadingItems = true) }
            try {
                val page = api.items(sel.listId, s.tab.status, cursor)
                _state.update {
                    if (it.selection == sel && it.tab == s.tab) {
                        it.copy(items = RemindersLogic.merge(it.items, page.items, it.zone), nextCursor = page.nextCursor)
                    } else it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (ModuleErrors.isModuleDisabled(e)) controller.load()
            } finally {
                _state.update { it.copy(loadingItems = false) }
            }
        }
    }

    fun retry() = controller.load()
    fun refresh() = controller.refresh()

    fun select(selection: ListSelection?) {
        pageJob?.cancel()
        _state.update { it.copy(selection = selection, items = emptyList(), nextCursor = null, openReminderId = null) }
        if (selection != null) viewModelScope.launch { controller.reloadData() }
    }

    fun setTab(tab: ReminderTab) {
        if (tab == _state.value.tab) return
        pageJob?.cancel()
        _state.update { it.copy(tab = tab, items = emptyList(), nextCursor = null) }
        viewModelScope.launch { controller.reloadData() }
    }

    fun openReminder(id: String?) = _state.update { it.copy(openReminderId = id) }
}
