// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.reminders

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** EventKit priority: 0 none, 1–4 high, 5 medium, 6–9 low. */
enum class PriorityLevel(val marks: String) {
    NONE(""), LOW("!"), MEDIUM("!!"), HIGH("!!!");

    companion object {
        fun of(priority: Int): PriorityLevel = when (priority) {
            in 1..4 -> HIGH
            5 -> MEDIUM
            in 6..9 -> LOW
            else -> NONE
        }
    }
}

enum class DueTone { OVERDUE, TODAY, SOON, LATER }

/** A reminder's due moment on this phone: a floating date for all-day reminders, a local date-time otherwise. */
data class Due(val date: LocalDate, val time: LocalDateTime?) {
    val allDay: Boolean get() = time == null
}

data class DueChip(val due: Due, val tone: DueTone, val dayText: String)

object RemindersLogic {
    /** Null when there is no due date or it can't be parsed. All-day dates are floating (never shift with the zone). */
    fun due(r: ReminderDto, zone: ZoneId): Due? {
        val raw = r.dueAt ?: return null
        return runCatching {
            if (r.dueAllDay) Due(LocalDate.parse(raw.take(10)), null)
            else Instant.parse(raw).atZone(zone).toLocalDateTime().let { Due(it.toLocalDate(), it) }
        }.getOrNull()
    }

    /**
     * Chip for a due date. Overdue: a past day, or a timed reminder whose time has passed today. Completed reminders
     * are never "overdue".
     */
    fun chip(r: ReminderDto, now: LocalDateTime, zone: ZoneId): DueChip? {
        val due = due(r, zone) ?: return null
        val today = now.toLocalDate()
        val overdue = !r.completed && (due.date.isBefore(today) || (due.time != null && due.time.isBefore(now)))
        val tone = when {
            overdue -> DueTone.OVERDUE
            due.date == today -> DueTone.TODAY
            !due.date.isAfter(today.plusDays(7)) -> DueTone.SOON
            else -> DueTone.LATER
        }
        val dayText = when (due.date) {
            today -> "Today"
            today.plusDays(1) -> "Tomorrow"
            today.minusDays(1) -> "Yesterday"
            else -> ""
        }
        return DueChip(due, tone, dayText)
    }

    /**
     * The hub's order (docs/modules/APPLE_MODULES.md §5.2), applied again on the phone so merged pages stay ordered:
     * open first — by due (no date last), then title; completed — newest completion first.
     */
    fun sort(items: List<ReminderDto>, zone: ZoneId): List<ReminderDto> {
        val (open, done) = items.partition { !it.completed }
        val openSorted = open.sortedWith(
            compareBy<ReminderDto>(
                { due(it, zone) == null },
                { due(it, zone)?.let { d -> d.time ?: d.date.atStartOfDay() } },
                { it.title.lowercase() },
                { it.id },
            ),
        )
        val doneSorted = done.sortedWith(
            compareByDescending<ReminderDto> { it.completedAt?.let { c -> runCatching { Instant.parse(c) }.getOrNull() } }
                .thenBy { it.title.lowercase() }
                .thenBy { it.id },
        )
        return openSorted + doneSorted
    }

    /** Appends a page, dropping duplicates (a reminder can move between pages if the Mac syncs meanwhile). */
    fun merge(existing: List<ReminderDto>, page: List<ReminderDto>, zone: ZoneId): List<ReminderDto> {
        val byId = LinkedHashMap<String, ReminderDto>()
        existing.forEach { byId[it.id] = it }
        page.forEach { byId[it.id] = it }
        return sort(byId.values.toList(), zone)
    }
}
