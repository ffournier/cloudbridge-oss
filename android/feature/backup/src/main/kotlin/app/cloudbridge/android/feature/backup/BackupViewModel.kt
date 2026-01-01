// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.backup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.data.HubStatusState
import app.cloudbridge.android.core.data.StatusRepository
import app.cloudbridge.android.core.data.db.UploadEntity
import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.BackupScope
import app.cloudbridge.android.core.data.settings.BackupSources
import app.cloudbridge.android.core.data.settings.SettingsRepository
import app.cloudbridge.android.core.designsystem.BackupScopeAnswer
import app.cloudbridge.android.core.designsystem.InventorySummary
import app.cloudbridge.android.core.sync.BackupCounts
import app.cloudbridge.android.core.sync.BackupScheduler
import app.cloudbridge.android.core.sync.BackupStatusRepository
import app.cloudbridge.android.core.sync.DeviceConditions
import app.cloudbridge.android.core.sync.MediaInventory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DeviceStorage(val cacheBytes: Long, val freeBytes: Long)

/** Maps the dialog's answer to the persisted scope. */
fun BackupScopeAnswer.toScope(): BackupScope = when (kind) {
    BackupScopeAnswer.Kind.EVERYTHING -> BackupScope.Everything
    BackupScopeAnswer.Kind.ONLY_NEW -> BackupScope.OnlyNew
    BackupScopeAnswer.Kind.FROM_DATE -> BackupScope.FromDate(fromEpochMs)
}

fun MediaInventory.toSummary() = InventorySummary(photos, videos, bytes)

class BackupViewModel(
    private val backupStatus: BackupStatusRepository,
    private val settings: SettingsRepository,
    private val scheduler: BackupScheduler,
    statusRepository: StatusRepository,
    private val isPaired: () -> Boolean,
    private val storageProbe: () -> DeviceStorage,
    /** Read-only MediaStore count for the selected sources; null without media access. Called off the main thread. */
    private val inventoryProbe: (BackupSources) -> MediaInventory? = { null },
    /** Network and power state, for the "waiting for…" line. */
    private val conditionsProbe: () -> DeviceConditions = { DeviceConditions() },
) : ViewModel() {

    val counts: StateFlow<BackupCounts> = backupStatus.counts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BackupCounts())
    val active: StateFlow<UploadEntity?> = backupStatus.active
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val failed: StateFlow<List<UploadEntity>> = backupStatus.failed
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val prefs: StateFlow<BackupPreferences?> = settings.backup
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val hub: StateFlow<HubStatusState> = statusRepository.state

    private val _storage = MutableStateFlow<DeviceStorage?>(null)
    val storage: StateFlow<DeviceStorage?> = _storage.asStateFlow()

    private val _conditions = MutableStateFlow(DeviceConditions())
    val conditions: StateFlow<DeviceConditions> = _conditions.asStateFlow()

    private val _inventory = MutableStateFlow<MediaInventory?>(null)
    val inventory: StateFlow<MediaInventory?> = _inventory.asStateFlow()
    private val _counting = MutableStateFlow(false)
    val counting: StateFlow<Boolean> = _counting.asStateFlow()
    private var inventoryJob: Job? = null

    init {
        viewModelScope.launch {
            while (isActive) {
                refreshConditions()
                _storage.value = withContext(Dispatchers.IO) { storageProbe() }
                delay(15_000)
            }
        }
    }

    fun isPairedNow(): Boolean = isPaired()

    fun refreshConditions() {
        _conditions.value = runCatching { conditionsProbe() }.getOrDefault(DeviceConditions())
    }

    /** Counts what is on the phone for the current sources (for the choice dialog). */
    fun loadInventory() {
        if (inventoryJob?.isActive == true) return
        inventoryJob = viewModelScope.launch {
            _counting.value = true
            try {
                val sources = settings.backup.first().sources
                _inventory.value = withContext(Dispatchers.IO) { inventoryProbe(sources) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _inventory.value = null
            } finally {
                _counting.value = false
            }
        }
    }

    /** First enable (after the permission prompt) or the "Back up existing photos" action: persist and start. */
    fun chooseScope(answer: BackupScopeAnswer) = viewModelScope.launch {
        settings.chooseBackupScope(answer.toScope(), System.currentTimeMillis())
        val p = settings.backup.first()
        scheduler.apply(p, isPaired())
        scheduler.runSoon(p)
    }

    fun disableBackup() = viewModelScope.launch {
        settings.setBackupEnabled(false, System.currentTimeMillis())
        scheduler.apply(settings.backup.first(), isPaired())
    }

    /** Explicit user action: also lifts a "re-pair needed" stop for one more attempt. */
    fun backUpNow() = viewModelScope.launch {
        settings.setBackupAuthRejected(false)
        scheduler.runNow(settings.backup.first())
    }

    fun retryAll() = viewModelScope.launch {
        backupStatus.retryAll()
        scheduler.runNow(settings.backup.first())
    }

    fun retry(id: Long) = viewModelScope.launch {
        backupStatus.retry(id)
        scheduler.runNow(settings.backup.first())
    }
}
