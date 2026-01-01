// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The part every Apple-module ViewModel shares: `/state` → [ModuleGate], loading the module's data when the gate
 * allows it, and pull-to-refresh (`POST /refresh`, then re-check `/state` until a newer sync lands).
 *
 * [loadData] fetches the module's own routes into the ViewModel's in-memory state; it is called only while the gate
 * is [ModuleGate.Ready]. If it fails with `409 module_disabled` the gate switches to [ModuleGate.DisabledOnHub].
 */
class ModuleController(
    private val api: ModuleBaseApi,
    private val scope: CoroutineScope,
    private val loadData: suspend () -> Unit,
    private val clearData: () -> Unit,
    /** Re-checks after a refresh was accepted. The connector usually finishes a sync within seconds. */
    private val refreshPollsMs: List<Long> = listOf(2_500L, 5_000L, 10_000L),
) {
    private val _gate = MutableStateFlow<ModuleGate>(ModuleGate.Loading)
    val gate: StateFlow<ModuleGate> = _gate.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** One-shot user message (snackbar); the UI calls [consumeMessage] after showing it. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var lastState: ModuleStateDto? = null
    private var loadJob: Job? = null

    val state: ModuleStateDto? get() = lastState

    fun consumeMessage() {
        _message.value = null
    }

    /** Checks `/state` and loads data if allowed. Safe to call repeatedly (a running load is replaced). */
    fun load() {
        loadJob?.cancel()
        loadJob = scope.launch { checkAndLoad() }
    }

    private suspend fun checkAndLoad(): ModuleStateDto? {
        val st = try {
            api.state()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            setGate(ModuleGates.from(null, e))
            return null
        }
        lastState = st
        val gate = ModuleGates.from(st, null)
        setGate(gate)
        if (gate is ModuleGate.Ready) reloadData()
        return st
    }

    /** Reloads only the module's data (for example after a filter or month change). */
    suspend fun reloadData() {
        if (_gate.value !is ModuleGate.Ready) return
        try {
            loadData()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (ModuleErrors.isModuleDisabled(e)) setGate(ModuleGate.DisabledOnHub)
            else _message.value = e.message?.let { "Couldn't load: $it" } ?: "Couldn't load from the hub"
        }
    }

    /** Pull-to-refresh: ask the Mac for a fresh sync, then reload when a newer sync has landed (or after the polls). */
    fun refresh() {
        if (_refreshing.value) return
        _refreshing.value = true
        scope.launch {
            try {
                val before = lastState?.lastSyncAt
                val outcome = try {
                    api.refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is NotPairedYet) RefreshOutcome.Failed("Not paired") else RefreshOutcome.Failed(e.message ?: "Hub unreachable")
                }
                when (outcome) {
                    RefreshOutcome.Started -> {
                        for (wait in refreshPollsMs) {
                            delay(wait)
                            val st = checkAndLoad() ?: break
                            if (st.lastSyncAt != null && st.lastSyncAt != before) return@launch
                        }
                        _message.value = "Your Mac is still syncing. Showing the latest copy on the hub."
                    }
                    RefreshOutcome.DisabledOnHub -> setGate(ModuleGate.DisabledOnHub)
                    RefreshOutcome.ConnectorUnavailable -> {
                        _message.value = "Your Mac isn't sharing right now. Showing the latest copy on the hub."
                        checkAndLoad()
                    }
                    is RefreshOutcome.Failed -> {
                        _message.value = "Couldn't refresh: ${outcome.message}"
                        checkAndLoad()
                    }
                }
            } finally {
                _refreshing.value = false
            }
        }
    }

    private fun setGate(gate: ModuleGate) {
        // Data never outlives the permission to show it.
        if (!gate.canShowData) clearData()
        _gate.value = gate
    }
}
