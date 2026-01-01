// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.data.settings.AppPreferences
import app.cloudbridge.android.core.data.settings.BackupPreferences
import app.cloudbridge.android.core.data.settings.BackupScope
import app.cloudbridge.android.core.data.settings.BackupSources
import app.cloudbridge.android.core.data.settings.SettingsRepository
import app.cloudbridge.android.core.data.visibility.HubStepUpKey
import app.cloudbridge.android.core.data.visibility.VisibilityPolicy
import app.cloudbridge.android.core.data.visibility.VisibilityStatus
import app.cloudbridge.android.core.designsystem.BackupScopeAnswer
import app.cloudbridge.android.core.network.HubPathStatus
import app.cloudbridge.android.core.security.HubCredentials
import app.cloudbridge.android.core.sync.BackupScheduler
import app.cloudbridge.android.core.sync.FolderFilter
import app.cloudbridge.android.core.sync.MediaInventory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsViewModel(
    private val settings: SettingsRepository,
    private val scheduler: BackupScheduler,
    val credentials: StateFlow<HubCredentials?>,
    private val onUnpair: suspend () -> Unit,
    private val onClearCache: suspend () -> Unit,
    /** §5b hidden-photo protection. */
    val visibility: StateFlow<VisibilityStatus>,
    private val policyGateway: VisibilityPolicyGateway,
    /** The hub's policy as last received, persisted (display only, never unlocks content). */
    lastKnownPolicy: StateFlow<VisibilityPolicy?> = MutableStateFlow(null),
    /** What the hub reported about this device's step-up key (hub 0.2.2+). */
    hubStepUpKey: StateFlow<HubStepUpKey> = MutableStateFlow(HubStepUpKey.Unknown),
    /** Reads the phone's key digest and screen-lock state (Keystore/BiometricManager: called off the main thread). */
    private val stepUpEnvironment: () -> StepUpEnvironment = { StepUpEnvironment() },
    /** Read-only MediaStore count for the backup choice dialog; null without media access. */
    private val inventoryProbe: (BackupSources) -> MediaInventory? = { null },
    /** Current network path to the hub (Direct / Twingate / Unreachable), docs/NETWORKING.md. */
    val hubPath: StateFlow<HubPathStatus> = MutableStateFlow(HubPathStatus.Checking),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    val backup: StateFlow<BackupPreferences?> = settings.backup
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val app: StateFlow<AppPreferences?> = settings.app
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val policyChanger = VisibilityPolicyChanger(policyGateway)

    private val _env = MutableStateFlow(StepUpEnvironment())

    /** Privacy panel: the hub's policy, the key status and which options can be chosen (and why not). */
    val policyUi: StateFlow<PolicyUiState> = combine(visibility, lastKnownPolicy, hubStepUpKey, credentials, _env) { status, last, hubKey, creds, env ->
        PolicyUi.build(status.policy ?: last, creds != null, hubKey, env)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, PolicyUiState())

    private val _inventory = MutableStateFlow<MediaInventory?>(null)
    val inventory: StateFlow<MediaInventory?> = _inventory.asStateFlow()
    private val _counting = MutableStateFlow(false)
    val counting: StateFlow<Boolean> = _counting.asStateFlow()

    init {
        // Pairing (or unpairing) replaces the key: re-read it whenever the credentials change.
        viewModelScope.launch { credentials.collect { refreshStepUpEnvironment() } }
    }

    /** Re-reads the key and screen-lock state (screen resume, after pairing, after a change). */
    fun refreshStepUpEnvironment() {
        viewModelScope.launch {
            _env.value = withContext(io) { runCatching { stepUpEnvironment() }.getOrDefault(StepUpEnvironment()) }
        }
    }

    /** Non-null while the Extended risk dialog is shown; the UI completes it with the user's answer. */
    private val _consentRequest = MutableStateFlow<CompletableDeferred<Boolean>?>(null)
    val consentRequest: StateFlow<CompletableDeferred<Boolean>?> = _consentRequest.asStateFlow()

    private val _policyMessage = MutableStateFlow<String?>(null)
    val policyMessage: StateFlow<String?> = _policyMessage.asStateFlow()

    private val _policyBusy = MutableStateFlow(false)
    val policyBusy: StateFlow<Boolean> = _policyBusy.asStateFlow()

    private var policyJob: Job? = null

    /**
     * Tightening applies directly; relaxing needs the step-up [signer] (and the consent dialog for Extended). An
     * option the panel shows as unavailable is refused here too. [policyBusy] is reset in `finally`, whatever happens
     * (cancelled prompt, hub error, ViewModel cleared).
     */
    fun selectPolicy(target: VisibilityPolicy, signer: StepUpSigner) {
        if (policyJob?.isActive == true) return
        val option = policyUi.value.options.firstOrNull { it.policy == target }
        if (option?.unavailable != null) {
            _policyMessage.value = option.unavailable.message
            return
        }
        policyJob = viewModelScope.launch {
            _policyBusy.value = true
            _policyMessage.value = null
            try {
                val consent = ExtendedRiskConsent {
                    val answer = CompletableDeferred<Boolean>()
                    _consentRequest.value = answer
                    try { answer.await() } finally { _consentRequest.value = null }
                }
                val result = policyChanger.change(policyUi.value.current, target, signer, consent)
                if (result is PolicyChangeResult.Applied) {
                    // Show the hub's own answer: re-read /visibility (and revocations) after the change.
                    try {
                        policyGateway.resync()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
                _policyMessage.value = when (result) {
                    is PolicyChangeResult.Applied ->
                        "Hidden photo protection set to ${result.policy.label}." + if (result.reverifying) " Re-verifying with your Mac…" else ""
                    PolicyChangeResult.Unchanged -> null
                    PolicyChangeResult.ConsentDeclined -> "Extended was not enabled."
                    PolicyChangeResult.AuthenticationFailed -> "Confirmation failed. The policy was not changed."
                    PolicyChangeResult.StepUpUnavailable -> ONLY_TIGHTEN_MESSAGE
                    is PolicyChangeResult.Failed -> result.message
                }
            } finally {
                _consentRequest.value?.cancel()
                _consentRequest.value = null
                _policyBusy.value = false
                refreshStepUpEnvironment()
            }
        }
    }

    private fun reschedule() = viewModelScope.launch {
        scheduler.apply(settings.backup.first(), credentials.value != null)
    }

    /**
     * Turning backup on: if the user hasn't chosen what to include yet, the screen shows the choice dialog
     * ([needsScopeChoice]) and backup starts with the answer ([chooseBackupScope]).
     */
    fun setBackupEnabled(on: Boolean) = viewModelScope.launch {
        settings.setBackupEnabled(on, System.currentTimeMillis())
        reschedule()
    }

    /** True if turning backup on must first ask what to include. */
    fun needsScopeChoice(): Boolean {
        val b = backup.value ?: return false // not loaded yet: never ask on unknown state
        return b.existingFromEpochMs == null
    }

    fun loadInventory() = viewModelScope.launch {
        _counting.value = true
        try {
            val sources = settings.backup.first().sources
            _inventory.value = withContext(io) { runCatching { inventoryProbe(sources) }.getOrNull() }
        } finally {
            _counting.value = false
        }
    }

    fun chooseBackupScope(answer: BackupScopeAnswer) = viewModelScope.launch {
        val scope = when (answer.kind) {
            BackupScopeAnswer.Kind.EVERYTHING -> BackupScope.Everything
            BackupScopeAnswer.Kind.ONLY_NEW -> BackupScope.OnlyNew
            BackupScopeAnswer.Kind.FROM_DATE -> BackupScope.FromDate(answer.fromEpochMs)
        }
        settings.chooseBackupScope(scope, System.currentTimeMillis())
        val p = settings.backup.first()
        scheduler.apply(p, credentials.value != null)
        scheduler.runSoon(p)
    }

    fun setSources(sources: BackupSources) = viewModelScope.launch {
        settings.setSources(sources)
        reschedule()
    }

    fun addCustomFolder(raw: String): Boolean {
        val folder = FolderFilter.normalizeFolder(raw) ?: return false
        val current = backup.value?.sources ?: return false
        setSources(current.copy(customFolders = current.customFolders + folder))
        return true
    }

    fun removeCustomFolder(folder: String) {
        val current = backup.value?.sources ?: return
        setSources(current.copy(customFolders = current.customFolders - folder))
    }

    fun setWifiOnly(v: Boolean) = viewModelScope.launch { settings.setWifiOnly(v); reschedule() }
    fun setChargingOnly(v: Boolean) = viewModelScope.launch { settings.setChargingOnly(v); reschedule() }
    fun setCacheSize(gb: Int) = viewModelScope.launch { settings.setCacheSizeGb(gb) }
    fun setAppLock(on: Boolean) = viewModelScope.launch { settings.setAppLock(on) }
    fun setLockTimeout(seconds: Int) = viewModelScope.launch { settings.setAppLockTimeout(seconds) }
    fun clearCache() = viewModelScope.launch { onClearCache() }
    fun unpair() = viewModelScope.launch { onUnpair() }
}
