// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.calendar

import app.cloudbridge.android.core.modulekit.Freshness
import app.cloudbridge.android.core.modulekit.ModuleConnectorState
import app.cloudbridge.android.core.modulekit.ModuleGate
import app.cloudbridge.android.core.modulekit.ModuleStateDto
import app.cloudbridge.android.core.modulekit.RefreshOutcome
import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val clock = Clock.fixed(Instant.parse("2026-11-27T10:00:00Z"), ZoneId.of("Europe/Rome"))

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class FakeCalendarApi : CalendarApi {
        var state = ModuleStateDto("calendar", true, ModuleConnectorState(true, true, true, null), "2026-11-27T09:58:00Z")
        var eventsError: Throwable? = null
        val eventQueries = mutableListOf<Pair<Instant, Instant>>()
        val calendars = listOf(CalendarDto("work", "Work", "#1E88E5"), CalendarDto("home", "Home", "#43A047"))
        val events = listOf(
            EventDto("e1", "work", "Standup", startAt = "2026-11-27T08:00:00Z", endAt = "2026-11-27T08:15:00Z"),
            EventDto("e2", "home", "Dinner", startAt = "2026-11-28T18:00:00Z", endAt = "2026-11-28T20:00:00Z"),
            EventDto("e3", "home", "Old", startAt = "2026-11-02T18:00:00Z", endAt = "2026-11-02T19:00:00Z"),
        )
        override suspend fun state() = state
        override suspend fun refresh() = RefreshOutcome.Started
        override suspend fun calendars() = CalendarsResponse(calendars)
        override suspend fun events(from: Instant, to: Instant, calendarId: String?, limit: Int): EventsResponse {
            eventsError?.let { throw it }
            eventQueries += from to to
            return EventsResponse(events.filter { Instant.parse(it.startAt) < to && Instant.parse(it.endAt) > from })
        }
    }

    private fun vm(api: CalendarApi) = CalendarViewModel(api, clock, Locale.UK, refreshPollsMs = listOf(10L))

    @Test
    fun readyLoadsCalendarsAndTheVisibleMonth() = runTest(dispatcher) {
        val api = FakeCalendarApi()
        val vm = vm(api)
        advanceUntilIdle()
        assertEquals(ModuleGate.Ready(Instant.parse("2026-11-27T09:58:00Z").toEpochMilli(), Freshness.LIVE), vm.gate.value)
        val s = vm.state.value
        assertEquals(YearMonth.of(2026, 11), s.month)
        assertEquals(2, s.calendars.size)
        assertEquals(3, s.events.size)
        // Agenda of the current month starts today: the 2 Nov event is not in it.
        assertEquals(listOf(LocalDate.of(2026, 11, 27), LocalDate.of(2026, 11, 28)), s.agenda.map { it.date })
        assertEquals(42, s.grid.size)
        assertEquals(LocalDate.of(2026, 10, 26), s.grid.first()) // UK weeks start on Monday
    }

    @Test
    fun disabledOnHubShowsNoData() = runTest(dispatcher) {
        val api = FakeCalendarApi().apply { state = state.copy(enabled = false) }
        val vm = vm(api)
        advanceUntilIdle()
        assertEquals(ModuleGate.DisabledOnHub, vm.gate.value)
        assertTrue(vm.state.value.events.isEmpty())
        assertTrue(api.eventQueries.isEmpty())
    }

    @Test
    fun macOfflineWithCachedDataStillShowsIt() = runTest(dispatcher) {
        val api = FakeCalendarApi().apply { state = state.copy(connector = ModuleConnectorState(online = false)) }
        val vm = vm(api)
        advanceUntilIdle()
        assertEquals(Freshness.MAC_OFFLINE, (vm.gate.value as ModuleGate.Ready).freshness)
        assertEquals(3, vm.state.value.events.size)
    }

    @Test
    fun waitingForFirstSyncLoadsNothing() = runTest(dispatcher) {
        val api = FakeCalendarApi().apply { state = state.copy(lastSyncAt = null) }
        val vm = vm(api)
        advanceUntilIdle()
        assertEquals(ModuleGate.WaitingFirstSync(true), vm.gate.value)
        assertTrue(api.eventQueries.isEmpty())
    }

    @Test
    fun disabledWhileBrowsingDropsTheData() = runTest(dispatcher) {
        val api = FakeCalendarApi()
        val vm = vm(api)
        advanceUntilIdle()
        api.eventsError = HubHttpException(409, "module_disabled", "off", null)
        vm.nextMonth()
        advanceUntilIdle()
        assertEquals(ModuleGate.DisabledOnHub, vm.gate.value)
        assertTrue(vm.state.value.events.isEmpty())
        assertTrue(vm.state.value.calendars.isEmpty())
    }

    @Test
    fun monthNavigationQueriesTheNewGrid() = runTest(dispatcher) {
        val api = FakeCalendarApi()
        val vm = vm(api)
        advanceUntilIdle()
        vm.nextMonth()
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(YearMonth.of(2026, 12), s.month)
        assertEquals(LocalDate.of(2026, 12, 1), s.selectedDate)
        assertEquals(2, api.eventQueries.size)
        assertEquals(LocalDate.of(2026, 11, 29), api.eventQueries.last().first.atZone(clock.zone).toLocalDate()) // grid 30 Nov − 1
        vm.goToToday()
        advanceUntilIdle()
        assertEquals(YearMonth.of(2026, 11), vm.state.value.month)
        assertEquals(LocalDate.of(2026, 11, 27), vm.state.value.selectedDate)
    }

    @Test
    fun calendarFilterHidesEventsWithoutRefetching() = runTest(dispatcher) {
        val api = FakeCalendarApi()
        val vm = vm(api)
        advanceUntilIdle()
        vm.toggleCalendar("home")
        assertEquals(listOf("e1"), vm.state.value.spans.map { it.event.id })
        vm.showAllCalendars()
        assertEquals(3, vm.state.value.spans.size)
        assertEquals(1, api.eventQueries.size)
    }

    @Test
    fun selectingADayInAnotherMonthMovesTheMonth() = runTest(dispatcher) {
        val vm = vm(FakeCalendarApi())
        advanceUntilIdle()
        vm.selectDate(LocalDate.of(2027, 1, 15))
        advanceUntilIdle()
        assertEquals(YearMonth.of(2027, 1), vm.state.value.month)
        assertEquals(LocalDate.of(2027, 1, 15), vm.state.value.selectedDate)
    }

    @Test
    fun openEventResolvesTheSpan() = runTest(dispatcher) {
        val vm = vm(FakeCalendarApi())
        advanceUntilIdle()
        vm.openEvent("e2")
        assertEquals("Dinner", vm.state.value.openEvent?.event?.title)
        vm.openEvent(null)
        assertEquals(null, vm.state.value.openEvent)
    }
}
