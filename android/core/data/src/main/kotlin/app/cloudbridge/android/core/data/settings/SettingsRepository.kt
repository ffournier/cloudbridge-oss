// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** Which folders feed the automatic backup. Camera is on by default once the user authorizes backup. */
data class BackupSources(
    val camera: Boolean = true,
    val screenshots: Boolean = false,
    val downloads: Boolean = false,
    val whatsApp: Boolean = false,
    val customFolders: Set<String> = emptySet(),
    val videos: Boolean = true,
)

data class BackupPreferences(
    val enabled: Boolean = false,
    /** Only media added after this instant is backed up automatically (set when backup is first enabled). */
    val baselineEpochMs: Long = 0,
    /**
     * The user's explicit choice of what already on the phone to include ([BackupScope]): 0 = everything,
     * = baseline for "only new from now", otherwise from that date. Null = not chosen yet (the app asks).
     */
    val existingFromEpochMs: Long? = null,
    val sources: BackupSources = BackupSources(),
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    /**
     * The hub answered 401/403 to the backup worker. Automatic runs stop (no request loop) until the phone is paired
     * again or the user taps "Back up now".
     */
    val authRejected: Boolean = false,
) {
    /** The oldest `date_added` eligible for discovery. */
    val discoveryCutoffEpochMs: Long
        get() = existingFromEpochMs?.let { minOf(it, baselineEpochMs) } ?: baselineEpochMs

    /** Backup is on but the user hasn't said whether existing photos are included: show the choice. */
    val needsInitialChoice: Boolean get() = enabled && existingFromEpochMs == null

    /** The scope as chosen, for display; null until chosen. */
    val scope: BackupScope?
        get() = existingFromEpochMs?.let { from ->
            when {
                from <= 0L -> BackupScope.Everything
                from >= baselineEpochMs -> BackupScope.OnlyNew
                else -> BackupScope.FromDate(from)
            }
        }
}

/** What the backup includes from what is already on the phone. */
sealed interface BackupScope {
    /** Everything already on the phone, then every new item (recommended). */
    data object Everything : BackupScope
    /** Only items added from now on. */
    data object OnlyNew : BackupScope
    /** Items added on or after [fromEpochMs], then every new item. */
    data class FromDate(val fromEpochMs: Long) : BackupScope

    companion object {
        /**
         * Pure mapping of a choice to the persisted values (unit tested). The baseline is set once, at the first
         * enable, and never moves; a wider choice later only lowers the cutoff, so nothing is ever re-queued twice
         * (the queue is unique per content URI, and the hub deduplicates by SHA-256).
         */
        fun persisted(choice: BackupScope, currentBaselineMs: Long, nowMs: Long): Pair<Long, Long> {
            val baseline = if (currentBaselineMs > 0) currentBaselineMs else nowMs
            val existingFrom = when (choice) {
                Everything -> 0L
                OnlyNew -> baseline
                is FromDate -> choice.fromEpochMs.coerceIn(0L, baseline)
            }
            return baseline to existingFrom
        }
    }
}

data class AppPreferences(
    val cacheSizeGb: Int = DEFAULT_CACHE_GB,
    val appLockEnabled: Boolean = false,
    val appLockTimeoutSeconds: Int = 60,
    val gridColumns: Int = 4,
) {
    companion object {
        const val DEFAULT_CACHE_GB = 1
        val CACHE_CHOICES_GB = listOf(1, 5, 10, 25)
        val LOCK_TIMEOUT_CHOICES_S = listOf(0, 30, 60, 300, 900)
    }
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "cloudbridge_settings")

class SettingsRepository(context: Context) {
    private val store = context.applicationContext.dataStore

    private object K {
        val backupEnabled = booleanPreferencesKey("backup_enabled")
        val baseline = longPreferencesKey("backup_baseline_ms")
        val existingFrom = longPreferencesKey("backup_existing_from_ms")
        val camera = booleanPreferencesKey("src_camera")
        val screenshots = booleanPreferencesKey("src_screenshots")
        val downloads = booleanPreferencesKey("src_downloads")
        val whatsApp = booleanPreferencesKey("src_whatsapp")
        val custom = stringSetPreferencesKey("src_custom")
        val videos = booleanPreferencesKey("src_videos")
        val wifiOnly = booleanPreferencesKey("wifi_only")
        val charging = booleanPreferencesKey("charging_only")
        val cacheGb = intPreferencesKey("cache_gb")
        val lock = booleanPreferencesKey("app_lock")
        val lockTimeout = intPreferencesKey("app_lock_timeout_s")
        val columns = intPreferencesKey("grid_columns")
        val lastModules = stringSetPreferencesKey("last_hub_modules")
        val authRejected = booleanPreferencesKey("backup_auth_rejected")
    }

    /** Module keys the hub last reported as available; lets offline browsing keep working when unreachable. */
    val lastHubModules: Flow<Set<String>> = store.data.map { it[K.lastModules] ?: emptySet() }

    suspend fun setLastHubModules(keys: Set<String>) = store.edit { it[K.lastModules] = keys }

    val backup: Flow<BackupPreferences> = store.data.map { p ->
        BackupPreferences(
            enabled = p[K.backupEnabled] ?: false,
            baselineEpochMs = p[K.baseline] ?: 0,
            existingFromEpochMs = p[K.existingFrom]?.takeIf { it >= 0 },
            sources = BackupSources(
                camera = p[K.camera] ?: true,
                screenshots = p[K.screenshots] ?: false,
                downloads = p[K.downloads] ?: false,
                whatsApp = p[K.whatsApp] ?: false,
                customFolders = p[K.custom] ?: emptySet(),
                videos = p[K.videos] ?: true,
            ),
            wifiOnly = p[K.wifiOnly] ?: true,
            chargingOnly = p[K.charging] ?: false,
            authRejected = p[K.authRejected] ?: false,
        )
    }

    suspend fun setBackupAuthRejected(rejected: Boolean) = store.edit {
        if (rejected) it[K.authRejected] = true else it.remove(K.authRejected)
    }

    val app: Flow<AppPreferences> = store.data.map { p ->
        AppPreferences(
            cacheSizeGb = (p[K.cacheGb] ?: AppPreferences.DEFAULT_CACHE_GB)
                .takeIf { it in AppPreferences.CACHE_CHOICES_GB } ?: AppPreferences.DEFAULT_CACHE_GB,
            appLockEnabled = p[K.lock] ?: false,
            appLockTimeoutSeconds = p[K.lockTimeout] ?: 60,
            gridColumns = (p[K.columns] ?: 4).coerceIn(2, 8),
        )
    }

    suspend fun currentBackup(): BackupPreferences = backup.first()
    suspend fun currentApp(): AppPreferences = app.first()

    suspend fun setBackupEnabled(enabled: Boolean, nowMs: Long) = store.edit { p ->
        p[K.backupEnabled] = enabled
        if (enabled && (p[K.baseline] ?: 0L) == 0L) p[K.baseline] = nowMs
    }

    /** `fromEpochMs = 0` backs up everything already on the phone. */
    suspend fun setBackupExisting(fromEpochMs: Long) = store.edit { it[K.existingFrom] = fromEpochMs.coerceAtLeast(0) }

    /**
     * The user's answer to "what should be backed up?" Turns backup on and persists the scope in one write, so the
     * question is never asked again for this pairing (it is reset by unpair).
     */
    suspend fun chooseBackupScope(choice: BackupScope, nowMs: Long) = store.edit { p ->
        val (baseline, existingFrom) = BackupScope.persisted(choice, p[K.baseline] ?: 0L, nowMs)
        p[K.backupEnabled] = true
        p[K.baseline] = baseline
        p[K.existingFrom] = existingFrom
    }

    suspend fun setSources(sources: BackupSources) = store.edit { p ->
        p[K.camera] = sources.camera
        p[K.screenshots] = sources.screenshots
        p[K.downloads] = sources.downloads
        p[K.whatsApp] = sources.whatsApp
        p[K.custom] = sources.customFolders
        p[K.videos] = sources.videos
    }

    suspend fun setWifiOnly(value: Boolean) = store.edit { it[K.wifiOnly] = value }
    suspend fun setChargingOnly(value: Boolean) = store.edit { it[K.charging] = value }
    suspend fun setCacheSizeGb(value: Int) = store.edit { it[K.cacheGb] = value }
    suspend fun setAppLock(enabled: Boolean) = store.edit { it[K.lock] = enabled }
    suspend fun setAppLockTimeout(seconds: Int) = store.edit { it[K.lockTimeout] = seconds }
    suspend fun setGridColumns(columns: Int) = store.edit { it[K.columns] = columns.coerceIn(2, 8) }

    /** Unpair: forget backup authorization and baseline; keep display preferences. */
    suspend fun resetBackup() = store.edit { p ->
        p.remove(K.backupEnabled)
        p.remove(K.baseline)
        p.remove(K.existingFrom)
        p.remove(K.lastModules)
        p.remove(K.authRejected)
    }
}
