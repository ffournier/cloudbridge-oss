// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import app.cloudbridge.android.core.data.AppModule

/** Top-level destinations. Keys double as shortcut ids and deep-link values. */
enum class Destination(val key: String) {
    HOME("home"), PHOTOS("photos"), BACKUP("backup"), SETTINGS("settings"),
    CALENDAR("calendar"), CONTACTS("contacts"), REMINDERS("reminders");

    companion object {
        fun fromKey(key: String?): Destination? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Launcher shortcuts that open a module directly. Dynamic shortcuts follow what the hub reports available; pinned
 * shortcuts are requested by the user from the dashboard.
 */
object Shortcuts {
    const val EXTRA_DESTINATION = "app.cloudbridge.android.extra.DESTINATION"

    fun intentFor(context: Context, destination: Destination): Intent =
        Intent(Intent.ACTION_VIEW)
            .setClass(context, MainActivity::class.java)
            .putExtra(EXTRA_DESTINATION, destination.key)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun info(context: Context, destination: Destination): ShortcutInfoCompat? {
        val (short, long, icon) = when (destination) {
            Destination.PHOTOS -> Triple(R.string.shortcut_photos_short, R.string.shortcut_photos_long, R.drawable.ic_shortcut_photos)
            Destination.BACKUP -> Triple(R.string.shortcut_backup_short, R.string.shortcut_backup_long, R.drawable.ic_shortcut_backup)
            Destination.SETTINGS -> Triple(R.string.shortcut_settings_short, R.string.shortcut_settings_long, R.drawable.ic_shortcut_settings)
            Destination.HOME, Destination.CALENDAR, Destination.CONTACTS, Destination.REMINDERS -> return null
        }
        return ShortcutInfoCompat.Builder(context, destination.key)
            .setShortLabel(context.getString(short))
            .setLongLabel(context.getString(long))
            .setIcon(IconCompat.createWithResource(context, icon))
            .setIntent(intentFor(context, destination))
            .build()
    }

    fun destinationFor(module: AppModule): Destination? = when (module) {
        AppModule.PHOTOS -> Destination.PHOTOS
        AppModule.BACKUP -> Destination.BACKUP
        AppModule.CALENDAR -> Destination.CALENDAR
        AppModule.CONTACTS -> Destination.CONTACTS
        AppModule.REMINDERS -> Destination.REMINDERS
        else -> null
    }

    fun updateDynamic(context: Context, modules: List<AppModule>) {
        val list = (modules.mapNotNull(::destinationFor) + Destination.SETTINGS)
            .take(ShortcutManagerCompat.getMaxShortcutCountPerActivity(context).coerceAtLeast(1))
            .mapNotNull { info(context, it) }
        runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, list) }
        // Keep pinned shortcuts consistent with availability.
        val disabled = listOf(Destination.PHOTOS, Destination.BACKUP)
            .filter { d -> modules.none { destinationFor(it) == d } }
            .map { it.key }
        if (disabled.isNotEmpty()) runCatching {
            ShortcutManagerCompat.disableShortcuts(context, disabled, "Not available on your hub right now")
        }
        val enabled = modules.mapNotNull(::destinationFor).mapNotNull { info(context, it) }
        if (enabled.isNotEmpty()) runCatching { ShortcutManagerCompat.enableShortcuts(context, enabled) }
    }

    fun canPin(context: Context): Boolean = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    fun requestPin(context: Context, destination: Destination): Boolean {
        val info = info(context, destination) ?: return false
        return runCatching { ShortcutManagerCompat.requestPinShortcut(context, info, null) }.getOrDefault(false)
    }
}
