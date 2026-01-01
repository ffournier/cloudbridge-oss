// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.cloudbridge.android.core.data.PairingFailure
import app.cloudbridge.android.core.data.PairingRepository
import app.cloudbridge.android.core.network.HostScope
import app.cloudbridge.android.core.network.PairingInfo
import app.cloudbridge.android.core.network.PairingParseException
import app.cloudbridge.android.core.network.PairingUriParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PairingUiState(
    val busy: Boolean = false,
    val error: String? = null,
    /** Shown before sending, so the user can compare the fingerprint with the hub's output. */
    val pending: PairingInfo? = null,
    val paired: Boolean = false,
    /** Advanced override for hosts outside private/loopback/link-local ranges. Reset for every new code. */
    val allowPublicHost: Boolean = false,
)

/** Pure confirmation rule, unit tested. */
object PairingGate {
    fun canPair(info: PairingInfo, typedSuffix: String, allowPublicHost: Boolean): Boolean =
        info.suffixMatches(typedSuffix) && (info.scope == HostScope.PRIVATE_NETWORK || allowPublicHost)
}

/** The pairing call; [PairingRepository.pair] in production. */
fun interface Pairer {
    suspend fun pair(info: PairingInfo, clientName: String, appVersion: String)
}

class PairingViewModel(
    private val repository: Pairer,
    private val clientName: String,
    private val appVersion: String,
) : ViewModel() {
    constructor(repository: PairingRepository, clientName: String, appVersion: String) :
        this(Pairer { info, name, version -> repository.pair(info, name, version) }, clientName, appVersion)

    private val _state = MutableStateFlow(PairingUiState())
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    fun onScanned(raw: String) {
        if (_state.value.busy || _state.value.pending != null) return
        PairingUriParser.parse(raw)
            .onSuccess { info -> _state.update { it.copy(pending = info, error = null, allowPublicHost = false) } }
            .onFailure { e -> _state.update { it.copy(error = (e as? PairingParseException)?.message ?: "Unreadable code") } }
    }

    fun onManual(link: String, host: String, port: String, code: String, ca: String) {
        val result = if (link.isNotBlank()) PairingUriParser.parse(link) else PairingUriParser.fromManual(host, port, code, ca)
        result
            .onSuccess { info -> _state.update { it.copy(pending = info, error = null, allowPublicHost = false) } }
            .onFailure { e -> _state.update { it.copy(error = (e as? PairingParseException)?.message ?: "Invalid input") } }
    }

    /** Ignored while a pairing is in flight: its outcome must be reported, and the dialog can't be reopened mid-way. */
    fun cancelPending() = _state.update { if (it.busy) it else it.copy(pending = null, allowPublicHost = false) }

    fun setAllowPublicHost(allow: Boolean) = _state.update { it.copy(allowPublicHost = allow) }

    /**
     * Pairs only when the typed fingerprint suffix matches and the host is on a private network (or the user
     * explicitly allowed a public address).
     *
     * Regression: the Pair button stayed enabled while the request was in flight (the confirmation
     * dialog stays up until the outcome is known), so a double tap started two pairings with the same one-time code.
     * At most one submission is accepted until the outcome is known: the busy check and the transition are one atomic
     * compare-and-set, and the UI disables the button and ignores the IME action while busy.
     */
    fun confirm(typedSuffix: String) {
        var accepted: PairingInfo? = null
        _state.update { current ->
            val info = current.pending
            if (current.busy || info == null || !PairingGate.canPair(info, typedSuffix, current.allowPublicHost)) {
                accepted = null
                current
            } else {
                accepted = info
                current.copy(busy = true, error = null)
            }
        }
        val info = accepted ?: return
        viewModelScope.launch {
            try {
                repository.pair(info, clientName, appVersion)
                _state.update { it.copy(busy = false, paired = true, pending = null) }
            } catch (e: PairingFailure.InProgress) {
                // Defensive: the repository refused a concurrent call (e.g. one started elsewhere). Never stay busy.
                _state.update { it.copy(busy = false, error = "Pairing already in progress. Wait a moment and try again.") }
            } catch (e: PairingFailure) {
                _state.update { it.copy(busy = false, error = e.message, pending = null) }
            } catch (e: Exception) {
                _state.update { it.copy(busy = false, error = "Pairing failed: ${e.message ?: e.javaClass.simpleName}", pending = null) }
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }
}
