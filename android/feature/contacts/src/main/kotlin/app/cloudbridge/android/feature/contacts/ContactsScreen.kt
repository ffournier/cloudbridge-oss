// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.contacts

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Business
import androidx.compose.material.icons.outlined.Cake
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PersonSearch
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.cloudbridge.android.core.designsystem.MessageState
import app.cloudbridge.android.core.modulekit.FreshnessBanner
import app.cloudbridge.android.core.modulekit.ModuleGate
import app.cloudbridge.android.core.modulekit.ModuleGateMessage
import app.cloudbridge.android.core.modulekit.ModuleMessages
import app.cloudbridge.android.core.modulekit.ModuleRefreshBox
import kotlinx.coroutines.launch

/** Read-only Contacts (docs/modules/APPLE_MODULES.md §5.3): alphabetical list with search, then the contact card. */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun ContactsRoute(viewModel: ContactsViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val gate by viewModel.gate.collectAsStateWithLifecycle()
    val refreshing by viewModel.controller.refreshing.collectAsStateWithLifecycle()
    val message by viewModel.controller.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    ModuleMessages(message, snackbar, viewModel.controller::consumeMessage)
    val navigator = rememberListDetailPaneScaffoldNavigator<String>()
    val backNavigationBehavior = BackNavigationBehavior.PopUntilScaffoldValueChange

    LaunchedEffect(gate) {
        if (gate !is ModuleGate.Ready && navigator.canNavigateBack()) navigator.navigateBack()
    }
    BackHandler(navigator.canNavigateBack()) {
        coroutineScope.launch {
            viewModel.open(null)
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
                        Text("Contacts", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(start = 20.dp, top = 12.dp))
                        ModuleGateMessage(gate, ContactsModule, onRetry = viewModel::retry)
                    }
                } else {
                    ListDetailPaneScaffold(
                        directive = navigator.scaffoldDirective,
                        value = navigator.scaffoldValue,
                        listPane = {
                            AnimatedPane {
                                ContactList(state, viewModel, onOpen = { id ->
                                    coroutineScope.launch {
                                        viewModel.open(id)
                                        navigator.navigateTo(ListDetailPaneScaffoldRole.Detail, id)
                                    }
                                })
                            }
                        },
                        detailPane = {
                            AnimatedPane {
                                if (state.openContactId == null) {
                                    if (detailVisible) MessageState(Icons.Outlined.Person, "Choose a contact", "Pick someone from the list to see their card.")
                                } else {
                                    ContactCard(state, showBack = !listVisible, onBack = {
                                        coroutineScope.launch {
                                            viewModel.open(null)
                                            navigator.navigateBack(backNavigationBehavior)
                                        }
                                    })
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ContactList(state: ContactsUiState, vm: ContactsViewModel, onOpen: (String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Text("Contacts", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 8.dp))
        OutlinedTextField(
            value = state.query,
            onValueChange = vm::setQuery,
            singleLine = true,
            placeholder = { Text("Search names, companies, email, phone") },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            trailingIcon = if (state.query.isNotEmpty()) ({
                IconButton(onClick = { vm.setQuery("") }) { Icon(Icons.Outlined.Clear, contentDescription = "Clear search") }
            }) else null,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        if (state.groups.isNotEmpty()) {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                item(key = "all") { FilterChip(selected = state.groupId == null, onClick = { vm.setGroup(null) }, label = { Text("All") }) }
                items(state.groups, key = { it.id }) { g ->
                    FilterChip(
                        selected = state.groupId == g.id,
                        onClick = { vm.setGroup(if (state.groupId == g.id) null else g.id) },
                        label = { Text("${g.name} · ${g.memberCount}", maxLines = 1) },
                        leadingIcon = { Icon(Icons.Outlined.Group, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    )
                }
            }
        }
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp)) else Spacer(Modifier.height(10.dp))
        val sections = state.sections
        if (sections.isEmpty() && !state.loading) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (state.query.isNotBlank()) MessageState(Icons.Outlined.PersonSearch, "No matches", "Nobody matches \"${state.query.trim()}\".")
                else MessageState(Icons.Outlined.Person, "No contacts", "Your Mac shared no contacts" + if (state.groupId != null) " in this group." else ".")
            }
            return
        }
        val listState = rememberLazyListState()
        val nearEnd by remember { derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index?.let { it >= listState.layoutInfo.totalItemsCount - 15 } == true } }
        LaunchedEffect(nearEnd, state.nextCursor) { if (nearEnd && state.nextCursor != null) vm.loadMore() }
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            sections.forEach { section ->
                stickyHeader(key = "h-${section.letter}-${section.items.first().id}") {
                    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            section.letter,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp).semantics { heading() },
                        )
                    }
                }
                items(section.items, key = { it.id }) { c -> ContactRow(c, selected = c.id == state.openContactId, onOpen = onOpen) }
            }
        }
    }
}

@Composable
private fun Avatar(initials: String, organization: Boolean, sizeDp: Int) {
    Box(
        Modifier.size(sizeDp.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (organization) {
            Icon(Icons.Outlined.Business, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size((sizeDp / 2).dp))
        } else {
            Text(initials, color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = if (sizeDp > 60) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun ContactRow(c: ContactSummary, selected: Boolean, onOpen: (String) -> Unit) {
    val secondary = c.organization?.takeIf { it.isNotBlank() && c.kind != "organization" }
    ListItem(
        headlineContent = { Text(c.displayName.ifBlank { "No name" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = secondary?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        leadingContent = { Avatar(ContactsLogic.initials(c), c.kind == "organization", 40) },
        colors = ListItemDefaults.colors(containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
        modifier = Modifier.padding(horizontal = 8.dp).clip(MaterialTheme.shapes.large).clickable { onOpen(c.id) },
    )
}

@Composable
private fun ContactCard(state: ContactsUiState, showBack: Boolean, onBack: () -> Unit) {
    val d = state.detail
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        if (showBack) IconButton(onClick = onBack, modifier = Modifier.padding(start = 8.dp, top = 8.dp)) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back to contacts")
        }
        when (d) {
            null if state.detailLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            null -> MessageState(Icons.Outlined.PersonSearch, "Contact not available",
                if (state.detailMissing) "It may have been deleted on your Mac. Pull to refresh the list." else "Couldn't load this contact.")
            else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Avatar(ContactsLogic.initials(d.givenName, d.familyName, d.displayName), d.kind == "organization", 88)
                        Text(d.displayName.ifBlank { "No name" }, style = MaterialTheme.typography.headlineSmall)
                        d.nickname?.takeIf { it.isNotBlank() }?.let { Text("“$it”", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        val work = listOfNotNull(d.jobTitle, d.department, d.organization.takeIf { d.kind != "organization" })
                            .filter { it.isNotBlank() }.joinToString(" · ")
                        if (work.isNotEmpty()) Text(work, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (d.phones.isNotEmpty()) CardSection {
                        d.phones.forEachIndexed { i, p ->
                            if (i > 0) HorizontalDivider()
                            val uri = ContactsLogic.telUri(p.value)
                            InfoRow(Icons.Outlined.Phone, p.label, p.value, actionLabel = "Call ${p.value}",
                                onClick = uri?.let { u -> { launch(context, Intent(Intent.ACTION_DIAL, u.toUri())) } })
                        }
                    }
                    if (d.emails.isNotEmpty()) CardSection {
                        d.emails.forEachIndexed { i, e ->
                            if (i > 0) HorizontalDivider()
                            val uri = ContactsLogic.mailtoUri(e.value)
                            InfoRow(Icons.Outlined.Email, e.label, e.value, actionLabel = "Email ${e.value}",
                                onClick = uri?.let { u -> { launch(context, Intent(Intent.ACTION_SENDTO, u.toUri())) } })
                        }
                    }
                    if (d.addresses.isNotEmpty()) CardSection {
                        d.addresses.forEachIndexed { i, a ->
                            if (i > 0) HorizontalDivider()
                            InfoRow(Icons.Outlined.Place, a.label, ContactsLogic.addressLines(a))
                        }
                    }
                    if (d.urls.isNotEmpty()) CardSection {
                        d.urls.forEachIndexed { i, u ->
                            if (i > 0) HorizontalDivider()
                            InfoRow(Icons.Outlined.Link, u.label, u.value)
                        }
                    }
                    val birthday = ContactsLogic.birthdayText(d.birthday)
                    val groups = d.groupIds.mapNotNull { state.group(it)?.name }
                    if (birthday != null || groups.isNotEmpty()) CardSection {
                        birthday?.let { InfoRow(Icons.Outlined.Cake, "birthday", it) }
                        if (birthday != null && groups.isNotEmpty()) HorizontalDivider()
                        if (groups.isNotEmpty()) InfoRow(Icons.Outlined.Group, "groups", groups.joinToString(", "))
                    }
                    Text("Read-only copy from your Mac. Edit contacts in Contacts on an Apple device.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun CardSection(content: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) { content() }
    }
}

@Composable
private fun InfoRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String?,
    value: String,
    actionLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClickLabel = actionLabel, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) { contentDescription = listOfNotNull(label, value).joinToString(": ") },
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            label?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(value, style = MaterialTheme.typography.bodyLarge, color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        }
    }
}

/** Opens the dialer or a mail draft; nothing is called or sent without the user acting in that app. */
private fun launch(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No dialer/mail app: nothing to do.
    }
}
