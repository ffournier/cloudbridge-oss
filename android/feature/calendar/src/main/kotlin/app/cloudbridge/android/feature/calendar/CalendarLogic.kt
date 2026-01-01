// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.calendar

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/**
 * An event placed on the phone's calendar.
 *
 * - Timed events: RFC 3339 instants converted to the phone's zone. An end exactly at midnight does not occupy the
 *   following day.
 * - All-day events: floating dates (docs/modules/APPLE_MODULES.md §5: only the date part of `start_at`/`end_at` is
 *   meaningful), so the day never shifts with the phone's time zone. The end date is **exclusive** (iCalendar
 *   convention: a one-day event on the 28th ends on the 29th); an end on or before the start is one day.
 */
data class EventSpan(
    val event: EventDto,
    val firstDay: LocalDate,
    val lastDay: LocalDate,
    val start: ZonedDateTime?,
    val end: ZonedDateTime?,
) {
    val allDay: Boolean get() = event.allDay
    val multiDay: Boolean get() = lastDay.isAfter(firstDay)
    fun covers(day: LocalDate): Boolean = !day.isBefore(firstDay) && !day.isAfter(lastDay)
}

/** How an event appears on one particular day of the agenda. */
enum class DayPart { ALL_DAY, TIMED, STARTS, CONTINUES, ENDS }

data class AgendaEntry(val span: EventSpan, val part: DayPart)

data class AgendaDay(val date: LocalDate, val entries: List<AgendaEntry>)

object CalendarLogic {
    const val GRID_CELLS = 42

    /** Null when the hub sent something unparseable (the event is skipped rather than shown on a wrong day). */
    fun span(event: EventDto, zone: ZoneId): EventSpan? = runCatching {
        if (event.allDay) {
            val first = floatingDate(event.startAt)
            val endExclusive = floatingDate(event.endAt)
            val last = if (endExclusive.isAfter(first)) endExclusive.minusDays(1) else first
            EventSpan(event, first, last, null, null)
        } else {
            val start = Instant.parse(event.startAt).atZone(zone)
            val end = Instant.parse(event.endAt).atZone(zone).let { if (it.isBefore(start)) start else it }
            val endDay = end.toLocalDate()
            val last = when {
                endDay.isAfter(start.toLocalDate()) && end.toLocalTime() == LocalTime.MIDNIGHT -> endDay.minusDays(1)
                else -> endDay
            }
            EventSpan(event, start.toLocalDate(), last, start, end)
        }
    }.getOrNull()

    private fun floatingDate(value: String): LocalDate = LocalDate.parse(value.take(10))

    fun spans(events: List<EventDto>, zone: ZoneId, hiddenCalendars: Set<String> = emptySet()): List<EventSpan> =
        events.asSequence().filter { it.calendarId !in hiddenCalendars }.mapNotNull { span(it, zone) }.toList()

    private val dayOrder = compareBy<AgendaEntry>(
        { if (it.part == DayPart.ALL_DAY || it.part == DayPart.CONTINUES) 0 else 1 },
        { it.span.start?.toInstant() ?: Instant.MIN },
        { it.span.event.title.lowercase() },
        { it.span.event.id },
    )

    fun partOn(span: EventSpan, day: LocalDate): DayPart = when {
        span.allDay -> DayPart.ALL_DAY
        !span.multiDay -> DayPart.TIMED
        day == span.firstDay -> DayPart.STARTS
        day == span.lastDay -> DayPart.ENDS
        else -> DayPart.CONTINUES
    }

    /** Entries for one day, all-day and continuing events first, then by start time and title. */
    fun dayEntries(spans: List<EventSpan>, day: LocalDate): List<AgendaEntry> =
        spans.filter { it.covers(day) }.map { AgendaEntry(it, partOn(it, day)) }.sortedWith(dayOrder)

    /**
     * Agenda for `[from, toInclusive]`: one section per day that has events (multi-day events appear on every day
     * they cover). [alwaysInclude] (normally today) gets a section even when empty, so "today" is never missing.
     */
    fun agenda(spans: List<EventSpan>, from: LocalDate, toInclusive: LocalDate, alwaysInclude: LocalDate? = null): List<AgendaDay> {
        if (toInclusive.isBefore(from)) return emptyList()
        val out = ArrayList<AgendaDay>()
        var day = from
        while (!day.isAfter(toInclusive)) {
            val entries = dayEntries(spans, day)
            if (entries.isNotEmpty() || day == alwaysInclude) out += AgendaDay(day, entries)
            day = day.plusDays(1)
        }
        return out
    }

    fun gridStart(month: YearMonth, firstDayOfWeek: DayOfWeek): LocalDate =
        month.atDay(1).with(TemporalAdjusters.previousOrSame(firstDayOfWeek))

    /** Six full weeks starting on [firstDayOfWeek], containing the whole month. */
    fun monthGrid(month: YearMonth, firstDayOfWeek: DayOfWeek): List<LocalDate> {
        val start = gridStart(month, firstDayOfWeek)
        return List(GRID_CELLS) { start.plusDays(it.toLong()) }
    }

    /** Events per grid day (for dots and the selected-day list). */
    fun byDay(spans: List<EventSpan>, days: List<LocalDate>): Map<LocalDate, List<AgendaEntry>> =
        days.associateWith { dayEntries(spans, it) }

    /**
     * The hub query covering the whole grid. One extra day on each side so all-day (floating) events and events near
     * midnight are never missed whatever the phone's zone; filtering by day happens on the phone.
     */
    fun queryRange(month: YearMonth, firstDayOfWeek: DayOfWeek, zone: ZoneId): Pair<Instant, Instant> {
        val start = gridStart(month, firstDayOfWeek).minusDays(1)
        val end = start.plusDays(GRID_CELLS + 2L)
        return start.atStartOfDay(zone).toInstant() to end.atStartOfDay(zone).toInstant()
    }
}
