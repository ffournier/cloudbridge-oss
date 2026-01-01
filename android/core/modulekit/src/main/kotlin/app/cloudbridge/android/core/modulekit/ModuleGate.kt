// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import java.time.Instant
import java.time.OffsetDateTime

/** How current the data shown from the hub is. */
enum class Freshness {
    /** The Mac is online and sharing this module: the hub copy follows the Mac. */
    LIVE,

    /** The Mac is offline: the hub serves its last copy. */
    MAC_OFFLINE,

    /** The Mac is online but no longer reports the module available (permission or opt-in just changed). */
    MAC_NOT_SHARING,
}

/** What a module screen may show, derived only from `/state` and the last error (docs/modules/APPLE_MODULES.md §8). */
sealed interface ModuleGate {
    data object Loading : ModuleGate
    data object NotPaired : ModuleGate

    /** The hub setting `CB_MODULES_ENABLED` does not include this module (`enabled:false` or `409 module_disabled`). */
    data object DisabledOnHub : ModuleGate

    /** Enabled on the hub, but the Mac does not share it: no local opt-in, permission denied, or app misconfigured. */
    data class NotOnMac(val issue: MacIssue) : ModuleGate

    /** Enabled everywhere it can be seen, but the hub has no completed sync yet. */
    data class WaitingFirstSync(val connectorOnline: Boolean) : ModuleGate

    /** Data can be shown. [lastSyncAtMs] is the last completed sync on the hub. */
    data class Ready(val lastSyncAtMs: Long?, val freshness: Freshness) : ModuleGate

    data class Failed(val message: String) : ModuleGate

    val canShowData: Boolean get() = this is Ready
}

/** Why the Mac does not share a module, from the connector's heartbeat (`connector.authorized` / `reason`). */
enum class MacIssue {
    /** The owner has not run `cloudbridge-connector module enable <id>` (or re-paired since). */
    NOT_ENABLED,

    /** macOS privacy permission not granted (System Settings › Privacy & Security). */
    PERMISSION_DENIED,

    /** The connector app lacks the usage description, so macOS cannot ask: update the connector. */
    CONNECTOR_UPDATE_NEEDED,

    /** The connector reported something else. */
    OTHER,
}

object ModuleGates {
    /** Connector `reason` values that mean the local opt-in is off. Anything unknown with authorized=true is OTHER. */
    // The connector's own values (bridge AppleModuleProvider.capability) come first; the rest are tolerated aliases.
    private val NOT_ENABLED_REASONS = setOf(
        "not_enabled_on_mac", "disabled", "disabled_on_mac", "not_enabled", "opt_in_off", "local_opt_in_off",
    )
    private val DENIED_REASONS = setOf(
        "permission_denied", "permission_restricted", "permission_write_only", "permission_not_requested",
        "denied", "restricted", "not_authorized", "write_only",
    )

    fun from(state: ModuleStateDto?, error: Throwable?): ModuleGate = when {
        error is NotPairedYet -> ModuleGate.NotPaired
        ModuleErrors.isModuleDisabled(error) -> ModuleGate.DisabledOnHub
        error != null -> ModuleGate.Failed(error.message ?: "The hub could not be reached")
        state == null -> ModuleGate.Loading
        !state.enabled -> ModuleGate.DisabledOnHub
        else -> fromEnabled(state)
    }

    private fun fromEnabled(state: ModuleStateDto): ModuleGate {
        val c = state.connector
        val lastSync = state.lastSyncAt?.let(::parseInstantMs)
        if (state.lastSyncAt != null) {
            val freshness = when {
                !c.online -> Freshness.MAC_OFFLINE
                c.available -> Freshness.LIVE
                else -> Freshness.MAC_NOT_SHARING
            }
            return ModuleGate.Ready(lastSync, freshness)
        }
        return when {
            !c.online -> ModuleGate.WaitingFirstSync(connectorOnline = false)
            c.available -> ModuleGate.WaitingFirstSync(connectorOnline = true)
            else -> ModuleGate.NotOnMac(issueOf(c))
        }
    }

    fun issueOf(c: ModuleConnectorState): MacIssue {
        val reason = c.reason?.lowercase()
        return when {
            reason == "usage_description_missing" -> MacIssue.CONNECTOR_UPDATE_NEEDED
            reason in DENIED_REASONS -> MacIssue.PERMISSION_DENIED
            // No report at all (an older connector, or the module never announced) reads as "not turned on".
            reason == null || reason in NOT_ENABLED_REASONS -> MacIssue.NOT_ENABLED
            !c.authorized -> MacIssue.PERMISSION_DENIED
            else -> MacIssue.OTHER
        }
    }

    /** RFC 3339 → epoch ms, or null when unparseable (never throws on hub input). */
    fun parseInstantMs(value: String): Long? =
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
}
