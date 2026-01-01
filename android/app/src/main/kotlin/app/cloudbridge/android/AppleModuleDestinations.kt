// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.Contacts
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.cloudbridge.android.core.modulekit.ModuleHttp
import app.cloudbridge.android.feature.calendar.CalendarClient
import app.cloudbridge.android.feature.calendar.CalendarRoute
import app.cloudbridge.android.feature.calendar.CalendarViewModel
import app.cloudbridge.android.feature.contacts.ContactsClient
import app.cloudbridge.android.feature.contacts.ContactsRoute
import app.cloudbridge.android.feature.contacts.ContactsViewModel
import app.cloudbridge.android.feature.reminders.RemindersClient
import app.cloudbridge.android.feature.reminders.RemindersRoute
import app.cloudbridge.android.feature.reminders.RemindersViewModel

// The read-only Apple modules (docs/modules/APPLE_MODULES.md): Calendar, Reminders, Contacts. They open from their
// dashboard tiles only (not from the navigation bar, which stays short), and keep their data in memory only.

/** Destinations reached from the dashboard but not shown in the navigation bar. */
internal val DASHBOARD_ONLY_DESTINATIONS = setOf(Destination.CALENDAR, Destination.CONTACTS, Destination.REMINDERS)

/** The pinned hub client of the current pairing, scoped to module routes; null while unpaired. */
private fun moduleHttp(container: AppContainer): ModuleHttp? =
    container.session.connection?.let { ModuleHttp(it.api.baseUrl, it.http) }

@Composable
internal fun AppleModuleDestination(container: AppContainer, destination: Destination) {
    when (destination) {
        Destination.CALENDAR -> {
            val vm: CalendarViewModel = viewModel(
                key = "calendar",
                factory = viewModelFactory { initializer { CalendarViewModel(CalendarClient { moduleHttp(container) }) } },
            )
            CalendarRoute(vm)
        }
        Destination.CONTACTS -> {
            val vm: ContactsViewModel = viewModel(
                key = "contacts",
                factory = viewModelFactory { initializer { ContactsViewModel(ContactsClient { moduleHttp(container) }) } },
            )
            ContactsRoute(vm)
        }
        Destination.REMINDERS -> {
            val vm: RemindersViewModel = viewModel(
                key = "reminders",
                factory = viewModelFactory { initializer { RemindersViewModel(RemindersClient { moduleHttp(container) }) } },
            )
            RemindersRoute(vm)
        }
        else -> Unit
    }
}

internal fun appleModuleIcon(destination: Destination): ImageVector? = when (destination) {
    Destination.CALENDAR -> Icons.Outlined.CalendarMonth
    Destination.CONTACTS -> Icons.Outlined.Contacts
    Destination.REMINDERS -> Icons.Outlined.Checklist
    else -> null
}

internal fun appleModuleLabel(destination: Destination): String? = when (destination) {
    Destination.CALENDAR -> "Calendar"
    Destination.CONTACTS -> "Contacts"
    Destination.REMINDERS -> "Reminders"
    else -> null
}
