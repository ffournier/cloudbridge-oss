// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.reminders

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.automirrored.outlined.PlaylistAddCheck
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffoldRole
import androidx.compose.material3.adaptive.layout.PaneAdaptedValue
import androidx.compose.material3.adaptive.navigation.BackNavigationBehavior
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.designsystem.SecureSheetProperties
import app.cloudbridge.android.core.modulekit.FreshnessBanner
import app.cloudbridge.android.core.modulekit.ModuleGate
import app.cloudbridge.android.core.modulekit.ModuleGateMessage
import app.cloudbridge.android.core.modulekit.ModuleGates
import app.cloudbridge.android.core.modulekit.ModuleMessages
import app.cloudbridge.android.core.modulekit.ModuleRefreshBox
import app.cloudbridge.android.core.modulekit.hubColor
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Read-only Reminders (docs/modules/APPLE_MODULES.md §5.2): lists, then a list's open and completed reminders. */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun RemindersRoute(viewModel: RemindersViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val gate by viewModel.gate.collectAsStateWithLifecycle()
    val refreshing by viewModel.controller.refreshing.collectAsStateWithLifecycle()
    val message by viewModel.controller.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    ModuleMessages(message, snackbar, viewModel.controller::consumeMessage)
    val navigator = rememberListDetailPaneScaffoldNavigator<String>()
    val backNavigationBehavior = BackNavigationBehavior.PopUntilScaffoldValueChange

    // Data gone (gate closed): leave the detail pane.
    LaunchedEffect(gate) {
        if (gate !is ModuleGate.Ready && navigator.canNavigateBack()) navigator.navigateBack()
    }
    BackHandler(navigator.canNavigateBack()) {
        coroutineScope.launch {
            viewModel.select(null)
            navigator.navigateBack(backNavigationBehavior)
        }
    }
    val listVisible = navigator.scaffoldValue[ListDetailPaneScaffoldRole.List] == PaneAdaptedValue.Expanded
    val detailVisible = navigator.scaffoldValue[ListDetailPaneScaffoldRole.Detail] == PaneAdaptedValue.Expanded

    Scaffold(modifier = modifier, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            FreshnessBanner(gate)
            ModuleRefreshBox(refreshing = refreshing, onRefresh = viewModel::refresh) {
                if (gate !is ModuleGate.Ready) {
                    Column(Modifier.fillMaxSize()) {
                        Text("Reminders", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(start = 20.dp, top = 12.dp))
                        ModuleGateMessage(gate, RemindersModule, onRetry = viewModel::retry)
                    }
                } else {
                    ListDetailPaneScaffold(
                        directive = navigator.scaffoldDirective,
                        value = navigator.scaffoldValue,
                        listPane = {
                            AnimatedPane {
                                ListsPane(state, onOpen = { sel ->
                                    coroutineScope.launch {
                                        viewModel.select(sel)
                                        navigator.navigateTo(
                                            ListDetailPaneScaffoldRole.Detail,
                                            sel.listId ?: "all"
                                        )
                                    }
                                })
                            }
                        },
                        detailPane = {
                            AnimatedPane {
                                if (state.selection == null) {
                                    if (detailVisible) MessageState(Icons.AutoMirrored.Outlined.PlaylistAddCheck, "Choose a list", "Pick a list to see its reminders.")
                                } else {
                                    ItemsPane(
                                        state = state,
                                        now = viewModel.now(),
                                        showBack = !listVisible,
                                        onBack = {
                                            coroutineScope.launch {
                                                viewModel.select(null)
                                                navigator.navigateBack(backNavigationBehavior)
                                            }
                                        },
                                        onTab = viewModel::setTab,
                                        onOpen = viewModel::openReminder,
                                        onLoadMore = viewModel::loadMore,
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }
    }
    state.openReminder?.let { ReminderSheet(it, state, viewModel.now(), onDismiss = { viewModel.openReminder(null) }) }
}

@Composable
private fun ListsPane(state: RemindersUiState, onOpen: (ListSelection) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Text("Reminders", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 8.dp))
        }
        item(key = "all") {
            ListRow(
                title = "All reminders",
                color = MaterialTheme.colorScheme.primary,
                count = state.totalOpen,
                subtitle = null,
                selected = state.selection == ListSelection.ALL,
                icon = true,
                onClick = { onOpen(ListSelection.ALL) },
            )
        }
        if (state.lists.isEmpty()) {
            item { Text("No lists on your Mac.", modifier = Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        items(state.lists, key = { it.id }) { list ->
            ListRow(
                title = list.title,
                color = hubColor(list.color, MaterialTheme.colorScheme.primary),
                count = list.openCount,
                subtitle = list.source,
                selected = state.selection?.listId == list.id,
                icon = false,
                onClick = { onOpen(ListSelection(list.id)) },
            )
        }
    }
}

@Composable
private fun ListRow(title: String, color: Color, count: Long, subtitle: String?, selected: Boolean, icon: Boolean, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = subtitle?.let { { Text(it, maxLines = 1) } },
        leadingContent = {
            Box(Modifier.size(34.dp).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
                Icon(
                    if (icon) Icons.Outlined.Inbox else Icons.AutoMirrored.Outlined.PlaylistAddCheck,
                    contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp),
                )
            }
        },
        trailingContent = { Text(Formats.count(count), style = MaterialTheme.typography.titleMedium) },
        colors = ListItemDefaults.colors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        ),
        modifier = Modifier
            .padding(horizontal = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = "$title, $count open" },
    )
}

@Composable
private fun ItemsPane(
    state: RemindersUiState,
    now: LocalDateTime,
    showBack: Boolean,
    onBack: () -> Unit,
    onTab: (ReminderTab) -> Unit,
    onOpen: (String) -> Unit,
    onLoadMore: () -> Unit,
) {
    val title = state.selectedList?.title ?: "All reminders"
    val accent = state.selectedList?.let { hubColor(it.color, MaterialTheme.colorScheme.primary) } ?: MaterialTheme.colorScheme.primary
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 8.dp, end = 20.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (showBack) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back to lists") }
            else Spacer(Modifier.size(12.dp))
            Text(title, style = MaterialTheme.typography.headlineMedium, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        PrimaryTabRow(selectedTabIndex = state.tab.ordinal) {
            ReminderTab.entries.forEach { tab ->
                Tab(selected = state.tab == tab, onClick = { onTab(tab) },
                    text = { Text(if (tab == ReminderTab.OPEN) "Open" else "Completed") })
            }
        }
        if (state.loadingItems) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))
        if (state.items.isEmpty() && !state.loadingItems) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (state.tab == ReminderTab.OPEN) MessageState(Icons.Outlined.TaskAlt, "All done", "No open reminders here.")
                else MessageState(Icons.Outlined.CheckCircle, "Nothing completed recently", "Reminders completed in the last 30 days appear here.")
            }
            return
        }
        val listState = rememberLazyListState()
        val nearEnd by remember { derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let { it >= listState.layoutInfo.totalItemsCount - 10 } == true } }
        LaunchedEffect(nearEnd, state.nextCursor) { if (nearEnd && state.nextCursor != null) onLoadMore() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(state = listState, modifier = Modifier.widthIn(max = 840.dp).fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(state.items, key = { it.id }) { r ->
                    ReminderRow(r, state, now, showList = state.selection?.listId == null, onOpen = onOpen)
                }
            }
        }
    }
}

private val timeFormat: DateTimeFormatter get() = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
private val dateFormat: DateTimeFormatter get() = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)

/** "Today", "Tomorrow 09:00", "3 Dec 2026"… */
internal fun dueText(chip: DueChip): String {
    val day = chip.dayText.ifEmpty { chip.due.date.format(dateFormat) }
    return chip.due.time?.let { "$day ${it.format(timeFormat)}" } ?: day
}

@Composable
private fun ReminderRow(r: ReminderDto, state: RemindersUiState, now: LocalDateTime, showList: Boolean, onOpen: (String) -> Unit) {
    val list = state.list(r.listId)
    val accent = hubColor(list?.color, MaterialTheme.colorScheme.primary)
    val chip = RemindersLogic.chip(r, now, state.zone)
    val priority = PriorityLevel.of(r.priority)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onOpen(r.id) }
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = listOfNotNull(
                    r.title,
                    if (r.completed) "completed" else null,
                    chip?.let { "due ${dueText(it)}" },
                    priority.takeIf { it != PriorityLevel.NONE }?.let { "${it.name.lowercase()} priority" },
                ).joinToString(", ")
            },
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Read-only status mark (not a checkbox: nothing can be changed from the phone).
        Box(
            Modifier.padding(top = 2.dp).size(22.dp).clip(CircleShape)
                .then(if (r.completed) Modifier.background(accent) else Modifier.border(2.dp, accent, CircleShape)),
            contentAlignment = Alignment.Center,
        ) {
            if (r.completed) Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (priority != PriorityLevel.NONE) {
                    Text(priority.marks + " ", color = accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
                }
                Text(
                    r.title.ifBlank { "Untitled reminder" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (r.completed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }
            r.notes?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                chip?.let { DueChipView(it) }
                if (r.recurring) Icon(Icons.Outlined.Repeat, contentDescription = "Repeats", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                if (showList && list != null) Text(list.title, style = MaterialTheme.typography.labelMedium, color = accent)
            }
        }
    }
}

@Composable
private fun DueChipView(chip: DueChip) {
    val scheme = MaterialTheme.colorScheme
    val (container, content) = when (chip.tone) {
        DueTone.OVERDUE -> scheme.errorContainer to scheme.onErrorContainer
        DueTone.TODAY -> scheme.primaryContainer to scheme.onPrimaryContainer
        DueTone.SOON -> scheme.secondaryContainer to scheme.onSecondaryContainer
        DueTone.LATER -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
    }
    AssistChip(
        onClick = {},
        enabled = false,
        label = { Text(dueText(chip), style = MaterialTheme.typography.labelMedium) },
        leadingIcon = { Icon(Icons.Outlined.Schedule, contentDescription = null, modifier = Modifier.size(14.dp)) },
        colors = AssistChipDefaults.assistChipColors(
            disabledContainerColor = container, disabledLabelColor = content, disabledLeadingIconContentColor = content,
        ),
        border = null,
        modifier = Modifier.height(28.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderSheet(r: ReminderDto, state: RemindersUiState, now: LocalDateTime, onDismiss: () -> Unit) {
    val list = state.list(r.listId)
    val chip = RemindersLogic.chip(r, now, state.zone)
    val priority = PriorityLevel.of(r.priority)
    ModalBottomSheet(onDismissRequest = onDismiss, properties = SecureSheetProperties) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            list?.let { Text(it.title, style = MaterialTheme.typography.labelLarge, color = hubColor(it.color, MaterialTheme.colorScheme.primary)) }
            Text(r.title.ifBlank { "Untitled reminder" }, style = MaterialTheme.typography.headlineSmall)
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Fact("Status", if (r.completed) "Completed" + (r.completedAt?.let { ModuleGates.parseInstantMs(it) }?.let { " · ${Formats.dateTime(it)}" } ?: "") else "Open")
                    chip?.let { Fact("Due", dueText(it) + if (it.tone == DueTone.OVERDUE) " · overdue" else "") }
                    if (priority != PriorityLevel.NONE) Fact("Priority", priority.name.lowercase().replaceFirstChar { it.uppercase() })
                    if (r.recurring) Fact("Repeats", "Yes")
                    r.modifiedAt?.let { ModuleGates.parseInstantMs(it) }?.let { Fact("Changed", Formats.dateTime(it)) }
                }
            }
            r.notes?.takeIf { it.isNotBlank() }?.let {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.Notes, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(it, style = MaterialTheme.typography.bodyLarge)
                }
            }
            r.url?.takeIf { it.isNotBlank() }?.let {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Icon(Icons.Outlined.Link, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text("Read-only copy from your Mac. Edit reminders in Reminders on an Apple device.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Close") }
        }
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Row {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.widthIn(min = 88.dp))
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
