// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.reminders

import app.cloudbridge.android.core.modulekit.ModuleConnectorState
import app.cloudbridge.android.core.modulekit.ModuleGate
import app.cloudbridge.android.core.modulekit.ModuleStateDto
import app.cloudbridge.android.core.modulekit.RefreshOutcome
import app.cloudbridge.android.core.network.HubJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Synthetic reminders only. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemindersTest {
    private val zone = ZoneId.of("Europe/Rome")
    private val now = LocalDateTime.of(2026, 11, 27, 11, 0)

    private fun r(
        id: String, title: String = id, due: String? = null, allDay: Boolean = false, priority: Int = 0,
        completed: Boolean = false, completedAt: String? = null, list: String = "l1",
    ) = ReminderDto(id = id, listId = list, title = title, dueAt = due, dueAllDay = allDay, priority = priority,
        completed = completed, completedAt = completedAt)

    @Test
    fun decodesTheContract() {
        val page = HubJson.decodeFromString(
            ReminderPage.serializer(),
            """{"items":[{"id":"aa","list_id":"l1","title":"Buy milk","notes":null,"url":null,"due_at":"2026-11-28T00:00:00Z",
               "due_all_day":true,"start_at":null,"priority":1,"completed":false,"completed_at":null,
               "created_at":"2026-11-20T10:00:00Z","modified_at":"2026-11-21T10:00:00Z","recurring":true}],"next_cursor":"c2"}""",
        )
        val item = page.items.single()
        assertTrue(item.dueAllDay && item.recurring)
        assertEquals("c2", page.nextCursor)
        val lists = HubJson.decodeFromString(ReminderListsResponse.serializer(),
            """{"lists":[{"id":"l1","title":"Groceries","color":"#FF9500","source":"iCloud","open_count":4,"completed_count":2}]}""")
        assertEquals(4L, lists.lists.single().openCount)
    }

    @Test
    fun priorityLevels() {
        assertEquals(PriorityLevel.NONE, PriorityLevel.of(0))
        assertEquals(PriorityLevel.HIGH, PriorityLevel.of(1))
        assertEquals(PriorityLevel.HIGH, PriorityLevel.of(4))
        assertEquals(PriorityLevel.MEDIUM, PriorityLevel.of(5))
        assertEquals(PriorityLevel.LOW, PriorityLevel.of(9))
        assertEquals(PriorityLevel.NONE, PriorityLevel.of(42))
    }

    @Test
    fun dueChips() {
        assertEquals(DueTone.TODAY, RemindersLogic.chip(r("a", due = "2026-11-27T00:00:00Z", allDay = true), now, zone)!!.tone)
        // Timed today but already past → overdue; later today → today.
        assertEquals(DueTone.OVERDUE, RemindersLogic.chip(r("b", due = "2026-11-27T08:00:00Z"), now, zone)!!.tone)
        assertEquals(DueTone.TODAY, RemindersLogic.chip(r("c", due = "2026-11-27T16:00:00Z"), now, zone)!!.tone)
        assertEquals(DueTone.OVERDUE, RemindersLogic.chip(r("d", due = "2026-11-20T00:00:00Z", allDay = true), now, zone)!!.tone)
        assertEquals(DueTone.SOON, RemindersLogic.chip(r("e", due = "2026-11-30T00:00:00Z", allDay = true), now, zone)!!.tone)
        assertEquals(DueTone.LATER, RemindersLogic.chip(r("f", due = "2027-01-10T00:00:00Z", allDay = true), now, zone)!!.tone)
        assertEquals("Tomorrow", RemindersLogic.chip(r("g", due = "2026-11-28T00:00:00Z", allDay = true), now, zone)!!.dayText)
        // A completed reminder is never overdue.
        assertTrue(RemindersLogic.chip(r("h", due = "2026-11-20T00:00:00Z", allDay = true, completed = true), now, zone)!!.tone != DueTone.OVERDUE)
        assertNull(RemindersLogic.chip(r("i"), now, zone))
        assertNull(RemindersLogic.chip(r("j", due = "not a date"), now, zone))
    }

    @Test
    fun allDayDueDatesFloat() {
        val item = r("a", due = "2026-11-28T00:00:00Z", allDay = true)
        for (z in listOf(ZoneId.of("Asia/Tokyo"), ZoneId.of("America/Los_Angeles"))) {
            assertEquals(LocalDate.of(2026, 11, 28), RemindersLogic.due(item, z)!!.date)
        }
    }

    @Test
    fun sortOpenByDueThenTitleCompletedNewestFirst() {
        val items = listOf(
            r("n2", title = "zebra"),
            r("d2", title = "b", due = "2026-11-29T00:00:00Z", allDay = true),
            r("c1", title = "done old", completed = true, completedAt = "2026-11-01T10:00:00Z"),
            r("d1", title = "a", due = "2026-11-28T09:00:00Z"),
            r("n1", title = "Apple"),
            r("c2", title = "done new", completed = true, completedAt = "2026-11-26T10:00:00Z"),
            r("d3", title = "a2", due = "2026-11-29T00:00:00Z", allDay = true),
        )
        assertEquals(listOf("d1", "d3", "d2", "n1", "n2", "c2", "c1"), RemindersLogic.sort(items, zone).map { it.id })
    }

    @Test
    fun mergeDropsDuplicates() {
        val first = listOf(r("a", due = "2026-11-28T00:00:00Z", allDay = true), r("b"))
        val merged = RemindersLogic.merge(first, listOf(r("b", title = "b updated"), r("c")), zone)
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        assertEquals("b updated", merged[1].title)
    }

    // ---- ViewModel ----

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private class FakeApi : RemindersApi {
        var state = ModuleStateDto("reminders", true, ModuleConnectorState(true, true, true, null), "2026-11-27T09:00:00Z")
        val calls = mutableListOf<Triple<String?, ReminderStatus, String?>>()
        override suspend fun state() = state
        override suspend fun refresh() = RefreshOutcome.Started
        override suspend fun lists() = ReminderListsResponse(listOf(ReminderListDto("l1", "Groceries", openCount = 3), ReminderListDto("l2", "Work", openCount = 1)))
        override suspend fun items(listId: String?, status: ReminderStatus, cursor: String?, limit: Int): ReminderPage {
            calls += Triple(listId, status, cursor)
            return when {
                status == ReminderStatus.COMPLETED -> ReminderPage(listOf(ReminderDto("c", listId ?: "l1", "done", completed = true, completedAt = "2026-11-26T10:00:00Z")))
                cursor == null -> ReminderPage(listOf(ReminderDto("a", listId ?: "l1", "first")), nextCursor = "p2")
                else -> ReminderPage(listOf(ReminderDto("b", listId ?: "l1", "second")))
            }
        }
    }

    private val clock = Clock.fixed(Instant.parse("2026-11-27T10:00:00Z"), zone)

    @Test
    fun listsLoadFirstItemsOnSelection() = runTest(dispatcher) {
        val api = FakeApi()
        val vm = RemindersViewModel(api, clock, refreshPollsMs = listOf(10L))
        advanceUntilIdle()
        assertTrue(vm.gate.value is ModuleGate.Ready)
        assertEquals(4L, vm.state.value.totalOpen)
        assertTrue(api.calls.isEmpty()) // nothing selected yet
        vm.select(ListSelection("l1"))
        advanceUntilIdle()
        assertEquals(listOf("a"), vm.state.value.items.map { it.id })
        assertEquals("p2", vm.state.value.nextCursor)
        vm.loadMore()
        advanceUntilIdle()
        assertEquals(listOf("a", "b"), vm.state.value.items.map { it.id })
        assertNull(vm.state.value.nextCursor)
        assertEquals(Triple("l1", ReminderStatus.OPEN, "p2"), api.calls.last())
    }

    @Test
    fun completedTabAndAllLists() = runTest(dispatcher) {
        val api = FakeApi()
        val vm = RemindersViewModel(api, clock, refreshPollsMs = listOf(10L))
        advanceUntilIdle()
        vm.select(ListSelection.ALL)
        vm.setTab(ReminderTab.COMPLETED)
        advanceUntilIdle()
        assertEquals(Triple(null, ReminderStatus.COMPLETED, null), api.calls.last())
        assertEquals(listOf("c"), vm.state.value.items.map { it.id })
    }

    @Test
    fun disabledShowsNothing() = runTest(dispatcher) {
        val api = FakeApi().apply { state = state.copy(enabled = false) }
        val vm = RemindersViewModel(api, clock)
        advanceUntilIdle()
        assertEquals(ModuleGate.DisabledOnHub, vm.gate.value)
        assertTrue(vm.state.value.lists.isEmpty())
    }

    @Test
    fun notSharedFromMac() = runTest(dispatcher) {
        val api = FakeApi().apply { state = state.copy(connector = ModuleConnectorState(true, false, false, null), lastSyncAt = null) }
        val vm = RemindersViewModel(api, clock)
        advanceUntilIdle()
        assertTrue(vm.gate.value is ModuleGate.NotOnMac)
        assertTrue(vm.state.value.lists.isEmpty())
    }
}
