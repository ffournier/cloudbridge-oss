// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.calendar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.AccessTime
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.EventBusy
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.SecureSheetProperties
import app.cloudbridge.android.core.modulekit.FreshnessBanner
import app.cloudbridge.android.core.modulekit.ModuleGate
import app.cloudbridge.android.core.modulekit.ModuleGateMessage
import app.cloudbridge.android.core.modulekit.ModuleMessages
import app.cloudbridge.android.core.modulekit.ModuleRefreshBox
import app.cloudbridge.android.core.modulekit.hubColor
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/** Read-only Calendar (docs/modules/APPLE_MODULES.md §5.1): agenda and month views of the hub copy. */
@Composable
fun CalendarRoute(viewModel: CalendarViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val gate by viewModel.gate.collectAsStateWithLifecycle()
    val refreshing by viewModel.controller.refreshing.collectAsStateWithLifecycle()
    val message by viewModel.controller.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    ModuleMessages(message, snackbar, viewModel.controller::consumeMessage)

    Scaffold(modifier = modifier, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            CalendarHeader(state, gate is ModuleGate.Ready, viewModel)
            FreshnessBanner(gate)
            if (gate is ModuleGate.Ready && state.calendars.size > 1) CalendarChips(state, viewModel)
            if (state.loadingEvents) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))
            if (state.truncated) {
                Text(
                    "Showing the first events of this month only. Hide some calendars to see the rest.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
            }
            ModuleRefreshBox(refreshing = refreshing, onRefresh = viewModel::refresh) {
                if (gate !is ModuleGate.Ready) {
                    ModuleGateMessage(gate, CalendarModule, onRetry = viewModel::retry)
                } else when (state.mode) {
                    CalendarMode.AGENDA -> AgendaList(state, onOpen = viewModel::openEvent)
                    CalendarMode.MONTH -> MonthView(state, onSelect = viewModel::selectDate, onOpen = viewModel::openEvent)
                }
            }
        }
    }
    state.openEvent?.let { EventSheet(it, state, onDismiss = { viewModel.openEvent(null) }) }
}

@Composable
private fun CalendarHeader(state: CalendarUiState, ready: Boolean, vm: CalendarViewModel) {
    val locale = LocalLocale.current.platformLocale
    val monthTitle = state.month.month.getDisplayName(TextStyle.FULL_STANDALONE, locale)
        .replaceFirstChar { it.titlecase(locale) } + (if (state.month.year != state.today.year) " ${state.month.year}" else "")
    Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(monthTitle, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.weight(1f))
            if (ready) {
                IconButton(onClick = vm::previousMonth) { Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous month") }
                IconButton(onClick = vm::goToToday) { Icon(Icons.Outlined.Today, contentDescription = "Today") }
                IconButton(onClick = vm::nextMonth) { Icon(Icons.Outlined.ChevronRight, contentDescription = "Next month") }
            }
        }
        if (ready) {
            SingleChoiceSegmentedButtonRow(Modifier.padding(top = 8.dp, bottom = 4.dp, end = 8.dp).fillMaxWidth()) {
                CalendarMode.entries.forEachIndexed { i, mode ->
                    SegmentedButton(
                        selected = state.mode == mode,
                        onClick = { vm.setMode(mode) },
                        shape = SegmentedButtonDefaults.itemShape(index = i, count = CalendarMode.entries.size),
                    ) { Text(if (mode == CalendarMode.AGENDA) "Agenda" else "Month") }
                }
            }
        }
    }
}

@Composable
private fun CalendarChips(state: CalendarUiState, vm: CalendarViewModel) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 4.dp),
    ) {
        items(state.calendars, key = { it.id }) { cal ->
            val shown = cal.id !in state.hiddenCalendarIds
            FilterChip(
                selected = shown,
                onClick = { vm.toggleCalendar(cal.id) },
                label = { Text(cal.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { ColorDot(hubColor(cal.color, MaterialTheme.colorScheme.primary), 10) },
                colors = FilterChipDefaults.filterChipColors(),
            )
        }
    }
}

@Composable
private fun ColorDot(color: Color, sizeDp: Int) {
    Box(Modifier.size(sizeDp.dp).clip(CircleShape).background(color))
}

private val timeFormat: DateTimeFormatter get() = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val dayFormat: DateTimeFormatter get() = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault())

private fun dayTitle(date: LocalDate, today: LocalDate): String = when (date) {
    today -> "Today · " + date.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault()))
    today.plusDays(1) -> "Tomorrow · " + date.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault()))
    else -> date.format(dayFormat).replaceFirstChar { it.titlecase(Locale.getDefault()) }
}

/** "09:00 – 10:00", "All day", "Starts 22:00", "Until 10:00", "All day (continues)". */
internal fun timeLabel(entry: AgendaEntry): String {
    val s = entry.span
    return when (entry.part) {
        DayPart.ALL_DAY -> if (s.multiDay) "All day · ${s.firstDay.dayOfMonth}–${s.lastDay.dayOfMonth}" else "All day"
        DayPart.TIMED -> "${s.start!!.format(timeFormat)} – ${s.end!!.format(timeFormat)}"
        DayPart.STARTS -> "Starts ${s.start!!.format(timeFormat)}"
        DayPart.ENDS -> "Until ${s.end!!.format(timeFormat)}"
        DayPart.CONTINUES -> "All day (continues)"
    }
}

@Composable
private fun AgendaList(state: CalendarUiState, onOpen: (String) -> Unit) {
    val days = state.agenda
    if (days.isEmpty() || days.all { it.entries.isEmpty() }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            MessageState(Icons.Outlined.EventBusy, "Nothing scheduled", "No events in the calendars shown for the rest of this month.")
        }
        return
    }
    val listState = rememberLazyListState()
    LaunchedEffect(state.month) { listState.scrollToItem(0) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            state = listState,
            modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            days.forEach { day ->
                item(key = "h-${day.date}") {
                    Text(
                        dayTitle(day.date, state.today),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (day.date == state.today) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp),
                    )
                }
                if (day.entries.isEmpty()) {
                    item(key = "e-${day.date}") {
                        Text("No events", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                    }
                }
                items(day.entries, key = { "${day.date}-${it.span.event.id}" }) { entry ->
                    EventRow(entry, state, onOpen)
                }
            }
        }
    }
}

@Composable
private fun EventRow(entry: AgendaEntry, state: CalendarUiState, onOpen: (String) -> Unit) {
    val e = entry.span.event
    val cal = state.calendar(e.calendarId)
    val color = hubColor(cal?.color, MaterialTheme.colorScheme.primary)
    val canceled = e.status == "canceled"
    val label = timeLabel(entry)
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 3.dp)
            .clickable { onOpen(e.id) }
            .semantics(mergeDescendants = true) { contentDescription = "${e.title}, $label" },
    ) {
        Row(Modifier.height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
            Box(Modifier.width(5.dp).fillMaxHeight().background(color))
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp).weight(1f)) {
                Text(
                    e.title.ifBlank { "Untitled event" },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textDecoration = if (canceled) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                )
                Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                e.location?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (e.recurring) {
                Icon(Icons.Outlined.Repeat, contentDescription = "Repeats", tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp).size(18.dp))
            }
        }
    }
}

@Composable
private fun MonthView(state: CalendarUiState, onSelect: (LocalDate) -> Unit, onOpen: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1.2f).verticalScroll(rememberScrollState())) { MonthGrid(state, onSelect) }
                Column(Modifier.weight(1f)) { SelectedDayList(state, onOpen) }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item { MonthGrid(state, onSelect) }
                item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                selectedDayItems(state, onOpen)
            }
        }
    }
}

@Composable
private fun MonthGrid(state: CalendarUiState, onSelect: (LocalDate) -> Unit) {
    val locale = LocalLocale.current.platformLocale
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            (0 until 7).forEach { i ->
                Text(
                    state.firstDayOfWeek.plus(i.toLong()).getDisplayName(TextStyle.NARROW_STANDALONE, locale),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        state.grid.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { day -> DayCell(day, state, Modifier.weight(1f), onSelect) }
            }
        }
    }
}

@Composable
private fun DayCell(day: LocalDate, state: CalendarUiState, modifier: Modifier, onSelect: (LocalDate) -> Unit) {
    val inMonth = day.month == state.month.month
    val selected = day == state.selectedDate
    val isToday = day == state.today
    val entries = state.byDay[day].orEmpty()
    val scheme = MaterialTheme.colorScheme
    val colors = entries.map { hubColor(state.calendar(it.span.event.calendarId)?.color, scheme.primary) }.distinct().take(3)
    Column(
        modifier
            .aspectRatio(0.9f)
            .padding(2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) scheme.primaryContainer else Color.Transparent)
            .then(if (isToday && !selected) Modifier.border(1.dp, scheme.primary, RoundedCornerShape(12.dp)) else Modifier)
            .clickable { onSelect(day) }
            .semantics(mergeDescendants = true) {
                contentDescription = "${day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL))}, ${entries.size} events"
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            day.dayOfMonth.toString(),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
            color = when {
                selected -> scheme.onPrimaryContainer
                !inMonth -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
                else -> scheme.onSurface
            },
        )
        Row(Modifier.padding(top = 4.dp).height(6.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            colors.forEach { ColorDot(it, 6) }
        }
    }
}

@Composable
private fun SelectedDayList(state: CalendarUiState, onOpen: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) { selectedDayItems(state, onOpen) }
}

private fun androidx.compose.foundation.lazy.LazyListScope.selectedDayItems(state: CalendarUiState, onOpen: (String) -> Unit) {
    val entries = CalendarLogic.dayEntries(state.spans, state.selectedDate)
    item(key = "sel-title") {
        Text(
            dayTitle(state.selectedDate, state.today),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
        )
    }
    if (entries.isEmpty()) {
        item(key = "sel-empty") {
            Text("No events", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp))
        }
    }
    items(entries, key = { "sel-${it.span.event.id}" }) { EventRow(it, state, onOpen) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EventSheet(span: EventSpan, state: CalendarUiState, onDismiss: () -> Unit) {
    val e = span.event
    val cal = state.calendar(e.calendarId)
    ModalBottomSheet(onDismissRequest = onDismiss, properties = SecureSheetProperties) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ColorDot(hubColor(cal?.color, MaterialTheme.colorScheme.primary), 12)
                Text(cal?.title ?: "Calendar", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(e.title.ifBlank { "Untitled event" }, style = MaterialTheme.typography.headlineSmall)
            if (e.status == "canceled") Text("Canceled", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
            DetailLine(Icons.Outlined.AccessTime, whenText(span))
            if (e.recurring) DetailLine(Icons.Outlined.Repeat, "Repeating event")
            e.location?.takeIf { it.isNotBlank() }?.let { DetailLine(Icons.Outlined.Place, it) }
            val people = listOfNotNull(
                e.organizer?.takeIf { it.isNotBlank() }?.let { "Organized by $it" },
                e.attendeeCount.takeIf { it > 0 }?.let { "$it invited" },
            ).joinToString(" · ")
            if (people.isNotEmpty()) DetailLine(Icons.Outlined.Group, people)
            e.url?.takeIf { it.isNotBlank() }?.let { DetailLine(Icons.Outlined.Link, it) }
            e.notes?.takeIf { it.isNotBlank() }?.let { DetailLine(Icons.AutoMirrored.Outlined.Notes, it) }
            Text(
                "Read-only copy from your Mac. Edit events in Calendar on an Apple device.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close") }
        }
    }
}

internal fun whenText(span: EventSpan): String {
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    val dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
    return when {
        span.allDay && !span.multiDay -> "${span.firstDay.format(date)} · All day"
        span.allDay -> "${span.firstDay.format(date)} – ${span.lastDay.format(date)} · All day"
        !span.multiDay -> "${span.start!!.format(date)} · ${span.start.format(timeFormat)} – ${span.end!!.format(timeFormat)}"
        else -> "${span.start!!.format(dateTime)} – ${span.end!!.format(dateTime)}"
    }
}

@Composable
private fun DetailLine(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}
