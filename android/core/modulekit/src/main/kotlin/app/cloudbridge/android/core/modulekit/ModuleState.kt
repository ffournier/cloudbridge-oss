// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// docs/modules/APPLE_MODULES.md §5: the routes every Apple module shares.

@Serializable
data class ModuleConnectorState(
    val online: Boolean = false,
    val available: Boolean = false,
    val authorized: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class ModuleWindow(val start: String? = null, val end: String? = null)

/** `GET /api/v1/m/<id>/state`: always 200, also while the module is disabled on the hub. */
@Serializable
data class ModuleStateDto(
    val module: String,
    val enabled: Boolean = false,
    val connector: ModuleConnectorState = ModuleConnectorState(),
    @SerialName("last_sync_at") val lastSyncAt: String? = null,
    val counts: Map<String, Long> = emptyMap(),
    val window: ModuleWindow? = null,
)

/** `202` body of `POST /api/v1/m/<id>/refresh`. */
@Serializable
data class RefreshAccepted(@SerialName("task_id") val taskId: String, val state: String = "pending")

sealed interface RefreshOutcome {
    data object Started : RefreshOutcome
    data object DisabledOnHub : RefreshOutcome
    data object ConnectorUnavailable : RefreshOutcome
    data class Failed(val message: String) : RefreshOutcome
}

/** Error codes of the module routes. */
object ModuleErrors {
    const val MODULE_DISABLED = "module_disabled"
    const val CONNECTOR_OFFLINE = "connector_offline"

    fun isModuleDisabled(t: Throwable?): Boolean =
        t is HubHttpException && t.status == 409 && t.code == MODULE_DISABLED
}

/** The two routes every module shares. Feature APIs extend this; tests replace it with fakes. */
interface ModuleBaseApi {
    suspend fun state(): ModuleStateDto
    suspend fun refresh(): RefreshOutcome
}

/**
 * [ModuleBaseApi] over [ModuleHttp]. [httpProvider] answers null while the phone is not paired (the session owns the
 * pinned client), and the call then fails with [NotPairedYet].
 */
open class ModuleBaseClient(
    protected val module: String,
    private val httpProvider: () -> ModuleHttp?,
) : ModuleBaseApi {
    protected fun http(): ModuleHttp = httpProvider() ?: throw NotPairedYet()

    override suspend fun state(): ModuleStateDto = http().let { it.get(it.url(module, "state"), ModuleStateDto.serializer()) }

    override suspend fun refresh(): RefreshOutcome {
        val h = http()
        val answer = h.postEmpty(h.url(module, "refresh"))
        return when {
            answer.status in 200..299 -> RefreshOutcome.Started
            else -> {
                val e = h.errorFrom(answer)
                when {
                    ModuleErrors.isModuleDisabled(e) -> RefreshOutcome.DisabledOnHub
                    e.status == 503 -> RefreshOutcome.ConnectorUnavailable
                    else -> RefreshOutcome.Failed(e.message)
                }
            }
        }
    }
}

class NotPairedYet : IllegalStateException("This phone is not paired with a CloudBridge hub")
