// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.calendar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.modulekit.ModuleController
import app.cloudbridge.android.core.modulekit.ModuleGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.WeekFields
import java.util.Locale

enum class CalendarMode { AGENDA, MONTH }

data class CalendarUiState(
    val mode: CalendarMode,
    val month: YearMonth,
    val today: LocalDate,
    val selectedDate: LocalDate,
    val firstDayOfWeek: DayOfWeek,
    val zone: ZoneId,
    val calendars: List<CalendarDto> = emptyList(),
    val hiddenCalendarIds: Set<String> = emptySet(),
    val events: List<EventDto> = emptyList(),
    val truncated: Boolean = false,
    val loadingEvents: Boolean = false,
    val openEventId: String? = null,
) {
    val spans: List<EventSpan> by lazy { CalendarLogic.spans(events, zone, hiddenCalendarIds) }
    val grid: List<LocalDate> by lazy { CalendarLogic.monthGrid(month, firstDayOfWeek) }
    val byDay: Map<LocalDate, List<AgendaEntry>> by lazy { CalendarLogic.byDay(spans, grid) }

    /** The agenda covers the visible month; the current month starts at today. */
    val agenda: List<AgendaDay> by lazy {
        val from = if (YearMonth.from(today) == month) today else month.atDay(1)
        CalendarLogic.agenda(spans, from, month.atEndOfMonth(), alwaysInclude = today.takeIf { YearMonth.from(it) == month })
    }
    val openEvent: EventSpan? by lazy { openEventId?.let { id -> events.firstOrNull { it.id == id } }?.let { CalendarLogic.span(it, zone) } }
    fun calendar(id: String): CalendarDto? = calendars.firstOrNull { it.id == id }
}

/**
 * Calendar screen state. Everything is held in memory only (docs/modules/APPLE_MODULES.md §1.4): leaving the screen
 * or clearing the ViewModel drops it.
 */
class CalendarViewModel(
    private val api: CalendarApi,
    clock: Clock = Clock.systemDefaultZone(),
    locale: Locale = Locale.getDefault(),
    refreshPollsMs: List<Long> = listOf(2_500L, 5_000L, 10_000L),
) : ViewModel() {
    private val zone = clock.zone
    private val today = LocalDate.now(clock)

    private val _state = MutableStateFlow(
        CalendarUiState(
            mode = CalendarMode.AGENDA,
            month = YearMonth.from(today),
            today = today,
            selectedDate = today,
            firstDayOfWeek = WeekFields.of(locale).firstDayOfWeek,
            zone = zone,
        ),
    )
    val state: StateFlow<CalendarUiState> = _state.asStateFlow()

    val controller = ModuleController(
        api = api,
        scope = viewModelScope,
        loadData = ::loadAll,
        clearData = { _state.update { it.copy(calendars = emptyList(), events = emptyList(), truncated = false, openEventId = null) } },
        refreshPollsMs = refreshPollsMs,
    )
    val gate: StateFlow<ModuleGate> get() = controller.gate

    init {
        controller.load()
    }

    private suspend fun loadAll() {
        val calendars = api.calendars().calendars
        _state.update { s -> s.copy(calendars = calendars, hiddenCalendarIds = s.hiddenCalendarIds.filterTo(HashSet()) { id -> calendars.any { it.id == id } }) }
        loadEvents()
    }

    private suspend fun loadEvents() {
        val s = _state.value
        val (from, to) = CalendarLogic.queryRange(s.month, s.firstDayOfWeek, zone)
        _state.update { it.copy(loadingEvents = true) }
        try {
            val r = api.events(from, to)
            // A month change while loading wins: only apply the answer for the month still shown.
            _state.update { if (it.month == s.month) it.copy(events = r.events, truncated = r.truncated) else it }
        } finally {
            _state.update { it.copy(loadingEvents = false) }
        }
    }

    fun retry() = controller.load()
    fun refresh() = controller.refresh()

    fun setMode(mode: CalendarMode) = _state.update { it.copy(mode = mode) }

    fun showMonth(month: YearMonth) {
        if (month == _state.value.month) return
        _state.update {
            val selected = if (YearMonth.from(it.today) == month) it.today else month.atDay(1)
            it.copy(month = month, selectedDate = selected, events = emptyList(), truncated = false)
        }
        viewModelScope.launch { controller.reloadData() }
    }

    fun previousMonth() = showMonth(_state.value.month.minusMonths(1))
    fun nextMonth() = showMonth(_state.value.month.plusMonths(1))
    fun goToToday() {
        showMonth(YearMonth.from(_state.value.today))
        _state.update { it.copy(selectedDate = it.today) }
    }

    fun selectDate(date: LocalDate) {
        val month = YearMonth.from(date)
        if (month != _state.value.month) showMonth(month)
        _state.update { it.copy(selectedDate = date) }
    }

    fun toggleCalendar(id: String) = _state.update {
        it.copy(hiddenCalendarIds = if (id in it.hiddenCalendarIds) it.hiddenCalendarIds - id else it.hiddenCalendarIds + id)
    }

    fun showAllCalendars() = _state.update { it.copy(hiddenCalendarIds = emptySet()) }

    fun openEvent(id: String?) = _state.update { it.copy(openEventId = id) }
}
