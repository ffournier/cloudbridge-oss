// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.calendar

import app.cloudbridge.android.core.network.HubJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** Synthetic events only. */
class CalendarLogicTest {
    private val rome = ZoneId.of("Europe/Rome")
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val la = ZoneId.of("America/Los_Angeles")

    private fun ev(id: String, start: String, end: String, allDay: Boolean = false, cal: String = "c1", title: String = id) =
        EventDto(id = id, calendarId = cal, title = title, startAt = start, endAt = end, allDay = allDay)

    @Test
    fun decodesTheContractExample() {
        val body = """{"events":[{"id":"0123456789abcdef0123456789abcdef","calendar_id":"fedcba9876543210fedcba9876543210",
            "title":"Design review","location":"Room 2","notes":null,"url":null,"start_at":"2026-11-28T09:00:00Z",
            "end_at":"2026-11-28T10:00:00Z","all_day":false,"timezone":"Europe/Rome","recurring":false,"status":"confirmed",
            "availability":"busy","organizer":"Alex","attendee_count":3}],"truncated":false}"""
        val r = HubJson.decodeFromString(EventsResponse.serializer(), body)
        val e = r.events.single()
        assertEquals("Design review", e.title)
        assertEquals("fedcba9876543210fedcba9876543210", e.calendarId)
        assertEquals(3, e.attendeeCount)
        assertNull(e.notes)
        assertFalse(r.truncated)

        val cals = HubJson.decodeFromString(
            CalendarsResponse.serializer(),
            """{"calendars":[{"id":"a","title":"Work","color":"#1E88E5","source":"iCloud","type":"caldav","writable":true,"event_count":12}]}""",
        )
        assertEquals(12L, cals.calendars.single().eventCount)
        assertEquals("caldav", cals.calendars.single().type)
    }

    @Test
    fun allDayDatesFloatAcrossZones() {
        val e = ev("a", "2026-11-28T00:00:00Z", "2026-11-29T00:00:00Z", allDay = true)
        for (zone in listOf(rome, tokyo, la)) {
            val s = CalendarLogic.span(e, zone)!!
            assertEquals(LocalDate.of(2026, 11, 28), s.firstDay)
            assertEquals(LocalDate.of(2026, 11, 28), s.lastDay) // exclusive end
            assertFalse(s.multiDay)
        }
    }

    @Test
    fun allDayEndOnOrBeforeStartIsOneDay() {
        val s = CalendarLogic.span(ev("a", "2026-11-28T00:00:00Z", "2026-11-28T00:00:00Z", allDay = true), la)!!
        assertEquals(s.firstDay, s.lastDay)
    }

    @Test
    fun multiDayAllDay() {
        val s = CalendarLogic.span(ev("trip", "2026-11-28T00:00:00Z", "2026-12-01T00:00:00Z", allDay = true), rome)!!
        assertEquals(LocalDate.of(2026, 11, 30), s.lastDay)
        assertTrue(s.covers(LocalDate.of(2026, 11, 29)))
        assertFalse(s.covers(LocalDate.of(2026, 12, 1)))
    }

    @Test
    fun timedEventsUseThePhoneZone() {
        // 23:30Z on the 28th is the 29th in Tokyo and still the 28th in LA.
        val e = ev("late", "2026-11-28T23:30:00Z", "2026-11-29T00:15:00Z")
        assertEquals(LocalDate.of(2026, 11, 29), CalendarLogic.span(e, tokyo)!!.firstDay)
        assertEquals(LocalDate.of(2026, 11, 28), CalendarLogic.span(e, la)!!.firstDay)
    }

    @Test
    fun timedEventEndingAtMidnightStaysOnOneDay() {
        val s = CalendarLogic.span(ev("eve", "2026-11-28T21:00:00Z", "2026-11-28T23:00:00Z"), rome)!! // 22:00–00:00 Rome
        assertEquals(LocalDate.of(2026, 11, 28), s.lastDay)
        assertFalse(s.multiDay)
    }

    @Test
    fun overnightTimedEventSpansTwoDaysWithParts() {
        val s = CalendarLogic.span(ev("night", "2026-11-28T21:00:00Z", "2026-11-29T05:00:00Z"), rome)!!
        assertTrue(s.multiDay)
        assertEquals(DayPart.STARTS, CalendarLogic.partOn(s, LocalDate.of(2026, 11, 28)))
        assertEquals(DayPart.ENDS, CalendarLogic.partOn(s, LocalDate.of(2026, 11, 29)))
        val long = CalendarLogic.span(ev("conf", "2026-11-27T08:00:00Z", "2026-11-30T16:00:00Z"), rome)!!
        assertEquals(DayPart.CONTINUES, CalendarLogic.partOn(long, LocalDate.of(2026, 11, 28)))
    }

    @Test
    fun unparseableEventsAreSkipped() {
        assertNull(CalendarLogic.span(ev("bad", "soon", "later"), rome))
        assertEquals(1, CalendarLogic.spans(listOf(ev("bad", "x", "y"), ev("ok", "2026-11-28T09:00:00Z", "2026-11-28T10:00:00Z")), rome).size)
    }

    @Test
    fun agendaGroupsByDayAllDayFirstThenTime() {
        val events = listOf(
            ev("b", "2026-11-28T14:00:00Z", "2026-11-28T15:00:00Z", title = "Lunch"),
            ev("a", "2026-11-28T08:00:00Z", "2026-11-28T09:00:00Z", title = "Standup"),
            ev("h", "2026-11-28T00:00:00Z", "2026-11-29T00:00:00Z", allDay = true, title = "Holiday"),
            ev("t", "2026-11-27T00:00:00Z", "2026-11-30T00:00:00Z", allDay = true, title = "Trip"),
            ev("x", "2026-12-02T08:00:00Z", "2026-12-02T09:00:00Z", title = "Out of range"),
        )
        val spans = CalendarLogic.spans(events, rome)
        val days = CalendarLogic.agenda(spans, LocalDate.of(2026, 11, 27), LocalDate.of(2026, 11, 30))
        assertEquals(listOf(LocalDate.of(2026, 11, 27), LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 29)), days.map { it.date })
        assertEquals(listOf("Holiday", "Trip", "Standup", "Lunch"), days[1].entries.map { it.span.event.title })
        assertEquals(listOf("Trip"), days[2].entries.map { it.span.event.title })
    }

    @Test
    fun agendaAlwaysShowsToday() {
        val days = CalendarLogic.agenda(emptyList(), LocalDate.of(2026, 11, 27), LocalDate.of(2026, 11, 30), alwaysInclude = LocalDate.of(2026, 11, 27))
        assertEquals(1, days.size)
        assertTrue(days.single().entries.isEmpty())
    }

    @Test
    fun hiddenCalendarsAreFiltered() {
        val events = listOf(ev("a", "2026-11-28T08:00:00Z", "2026-11-28T09:00:00Z", cal = "work"),
            ev("b", "2026-11-28T10:00:00Z", "2026-11-28T11:00:00Z", cal = "home"))
        assertEquals(listOf("b"), CalendarLogic.spans(events, rome, hiddenCalendars = setOf("work")).map { it.event.id })
    }

    @Test
    fun monthGridIsSixWeeksFromFirstDayOfWeek() {
        val nov = YearMonth.of(2026, 11) // 1 Nov 2026 is a Sunday
        val monday = CalendarLogic.monthGrid(nov, DayOfWeek.MONDAY)
        assertEquals(42, monday.size)
        assertEquals(LocalDate.of(2026, 10, 26), monday.first())
        assertTrue(monday.all { it.dayOfWeek == DayOfWeek.MONDAY || monday.indexOf(it) % 7 != 0 })
        assertTrue(monday.contains(LocalDate.of(2026, 11, 30)))
        val sunday = CalendarLogic.monthGrid(nov, DayOfWeek.SUNDAY)
        assertEquals(LocalDate.of(2026, 11, 1), sunday.first())
    }

    @Test
    fun byDayPlacesMultiDayEventsOnEveryCoveredCell() {
        val spans = CalendarLogic.spans(listOf(ev("t", "2026-11-27T00:00:00Z", "2026-11-30T00:00:00Z", allDay = true)), rome)
        val grid = CalendarLogic.monthGrid(YearMonth.of(2026, 11), DayOfWeek.MONDAY)
        val map = CalendarLogic.byDay(spans, grid)
        assertEquals(3, map.values.count { it.isNotEmpty() })
    }

    @Test
    fun queryRangeCoversTheGridWithADayOfMargin() {
        val (from, to) = CalendarLogic.queryRange(YearMonth.of(2026, 11), DayOfWeek.MONDAY, rome)
        assertEquals(Instant.parse("2026-10-24T22:00:00Z"), from) // 25 Oct 00:00 Rome (CEST)
        assertEquals(LocalDate.of(2026, 12, 8), to.atZone(rome).toLocalDate())
        assertTrue(java.time.Duration.between(from, to).toDays() <= 400)
    }
}
