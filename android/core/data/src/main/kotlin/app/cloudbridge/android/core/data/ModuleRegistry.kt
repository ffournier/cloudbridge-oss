// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data

import app.cloudbridge.android.core.network.model.StatusResponse

/**
 * Every module CloudBridge knows about. A module is shown on the dashboard (and gets a launcher shortcut) only when
 * the hub reports it available in `/api/v1/status` **and** this app build contains its screen. Modules the hub
 * offers that this build cannot open are counted separately so the UI can say so honestly.
 */
enum class AppModule(val key: String, val title: String, val implementedInThisBuild: Boolean) {
    PHOTOS("photos", "Photos", true),
    BACKUP("backup", "Camera backup", true),
    DRIVE("drive", "iCloud Drive", false),
    NOTES("notes", "Notes", false),
    CALENDAR("calendar", "Calendar", true),
    CONTACTS("contacts", "Contacts", true),
    REMINDERS("reminders", "Reminders", true),
    MAIL("mail", "Mail", false);

    companion object {
        fun fromKey(key: String?): AppModule? = entries.firstOrNull { it.key == key }
    }
}

data class ModuleAvailability(
    /** Available on the hub and openable in this build, in display order. */
    val usable: List<AppModule>,
    /** Available on the hub but not included in this app build. */
    val notInThisBuild: List<AppModule>,
)

object ModuleRegistry {
    fun isAvailableOnHub(module: AppModule, status: StatusResponse): Boolean {
        val photos = status.modules["photos"]
        return when (module) {
            AppModule.PHOTOS -> photos?.browse == true
            AppModule.BACKUP -> photos?.importSupported == true
            else -> status.modules[module.key]?.available == true
        }
    }

    fun availability(status: StatusResponse?): ModuleAvailability {
        if (status == null) return ModuleAvailability(emptyList(), emptyList())
        val onHub = AppModule.entries.filter { isAvailableOnHub(it, status) }
        return ModuleAvailability(
            usable = onHub.filter { it.implementedInThisBuild },
            notInThisBuild = onHub.filterNot { it.implementedInThisBuild },
        )
    }
}
