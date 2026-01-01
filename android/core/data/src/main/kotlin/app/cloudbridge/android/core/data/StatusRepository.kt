// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data

import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.model.StatusResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the app knows about the hub right now. Only observed values; nothing is assumed. */
data class HubStatusState(
    val paired: Boolean,
    /** null = not checked yet. */
    val reachable: Boolean?,
    val status: StatusResponse?,
    val checkedAtMs: Long?,
    val error: String?,
    val unauthorized: Boolean = false,
) {
    companion object {
        val Initial = HubStatusState(paired = false, reachable = null, status = null, checkedAtMs = null, error = null)
    }
}

/** Polls `GET /api/v1/status` every [intervalMs] while someone is observing, and on demand. */
class StatusRepository(
    private val session: HubSession,
    scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val intervalMs: Long = 30_000,
    private val shouldPoll: () -> Boolean = { true },
) {
    private val refreshRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var last: HubStatusState = HubStatusState.Initial

    val state: StateFlow<HubStatusState> = channelFlow {
        launch {
            session.state.collect { send(check()) }
        }
        launch {
            refreshRequests.collect { send(check()) }
        }
        while (true) {
            delay(intervalMs)
            if (shouldPoll()) send(check())
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), HubStatusState.Initial)

    fun refresh() {
        refreshRequests.tryEmit(Unit)
    }

    private suspend fun check(): HubStatusState {
        val api = session.api ?: return HubStatusState.Initial.also { last = it }
        val next = try {
            val status = withTimeoutOrNull(15_000) { api.status() }
            if (status == null) {
                last.copy(paired = true, reachable = false, checkedAtMs = clock(), error = "Hub did not answer in time")
            } else {
                HubStatusState(paired = true, reachable = true, status = status, checkedAtMs = clock(), error = null)
            }
        } catch (e: HubHttpException) {
            last.copy(
                paired = true,
                reachable = true,
                checkedAtMs = clock(),
                error = e.message,
                unauthorized = e.status == 401 || e.status == 403,
            )
        } catch (e: Exception) {
            // Keep the last known status for display, but report the hub as unreachable now.
            last.copy(paired = true, reachable = false, checkedAtMs = clock(), error = e.message ?: e.javaClass.simpleName)
        }
        last = next
        return next
    }
}
