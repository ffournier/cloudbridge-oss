// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import app.cloudbridge.android.core.designsystem.Formats

/** Static facts about one module, used for honest state messages. */
data class ModuleInfo(
    /** Module id on the hub and in `cloudbridge-connector module enable <id>`. */
    val id: String,
    /** "Calendar", "Reminders", "Contacts". */
    val title: String,
    /** The macOS privacy pane: "Calendars", "Reminders", "Contacts". */
    val macPrivacyPane: String,
)

data class GateText(val title: String, val body: String, val retry: Boolean)

/** Every user-facing state sentence, in one testable place. Never invents counts or times. */
object ModuleTexts {
    fun gate(gate: ModuleGate, info: ModuleInfo): GateText? = when (gate) {
        ModuleGate.Loading -> null
        is ModuleGate.Ready -> null
        ModuleGate.NotPaired -> GateText("Not paired", "Pair this phone with your CloudBridge hub in Settings first.", false)
        ModuleGate.DisabledOnHub -> GateText(
            "${info.title} is off on your hub",
            "${info.title} is off by default. The hub owner turns it on by adding \"${info.id}\" to " +
                "CB_MODULES_ENABLED on the hub. Nothing from ${info.title} is stored on the hub while it is off.",
            true,
        )
        is ModuleGate.NotOnMac -> when (gate.issue) {
            MacIssue.NOT_ENABLED -> GateText(
                "Not shared from your Mac yet",
                "On your Mac, run: cloudbridge-connector module enable ${info.id}. " +
                    "macOS will then ask once for access to ${info.macPrivacyPane}.",
                true,
            )
            MacIssue.PERMISSION_DENIED -> GateText(
                "Your Mac needs permission",
                "Allow CloudBridge Connector in System Settings › Privacy & Security › ${info.macPrivacyPane} on your Mac.",
                true,
            )
            MacIssue.CONNECTOR_UPDATE_NEEDED -> GateText(
                "Update the Mac connector",
                "This version of CloudBridge Connector can't ask macOS for access to ${info.macPrivacyPane}. " +
                    "Install the latest connector on your Mac.",
                true,
            )
            MacIssue.OTHER -> GateText(
                "Not available from your Mac",
                "Your Mac reports that ${info.title} can't be shared right now.",
                true,
            )
        }
        is ModuleGate.WaitingFirstSync -> if (gate.connectorOnline) {
            GateText("Syncing from your Mac", "Your Mac is sending ${info.title} to the hub for the first time. Pull to refresh in a moment.", true)
        } else {
            GateText("Waiting for your Mac", "${info.title} will appear after your Mac comes online and finishes its first sync.", true)
        }
        is ModuleGate.Failed -> GateText("Couldn't reach the hub", gate.message, true)
    }

    /** Banner for data that may be behind the Mac; null while live. */
    fun freshness(gate: ModuleGate.Ready, nowMs: Long = System.currentTimeMillis()): String? {
        val synced = gate.lastSyncAtMs?.let { "last synced ${Formats.relative(it, nowMs)}" } ?: "last sync time unknown"
        return when (gate.freshness) {
            Freshness.LIVE -> null
            Freshness.MAC_OFFLINE -> "Your Mac is offline · $synced"
            Freshness.MAC_NOT_SHARING -> "Your Mac stopped sharing · $synced"
        }
    }
}
