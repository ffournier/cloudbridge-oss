// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import app.cloudbridge.android.core.network.HubHttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleGateTest {
    private val info = ModuleInfo("calendar", "Calendar", "Calendars")

    private fun st(
        enabled: Boolean = true,
        online: Boolean = true,
        available: Boolean = true,
        authorized: Boolean = true,
        reason: String? = null,
        lastSync: String? = "2026-11-27T10:00:00Z",
    ) = ModuleStateDto("calendar", enabled, ModuleConnectorState(online, available, authorized, reason), lastSync)

    @Test
    fun disabledOnHubFromStateOrFrom409() {
        assertEquals(ModuleGate.DisabledOnHub, ModuleGates.from(st(enabled = false), null))
        val e = HubHttpException(409, "module_disabled", "off", null)
        assertEquals(ModuleGate.DisabledOnHub, ModuleGates.from(null, e))
        // A different 409 is a failure, not "disabled".
        assertTrue(ModuleGates.from(null, HubHttpException(409, "conflict", "x", null)) is ModuleGate.Failed)
    }

    @Test
    fun notPairedAndLoading() {
        assertEquals(ModuleGate.NotPaired, ModuleGates.from(null, NotPairedYet()))
        assertEquals(ModuleGate.Loading, ModuleGates.from(null, null))
    }

    @Test
    fun readyFreshness() {
        assertEquals(ModuleGate.Ready(1_795_773_600_000, Freshness.LIVE), ModuleGates.from(st(), null))
        assertEquals(Freshness.MAC_OFFLINE, (ModuleGates.from(st(online = false), null) as ModuleGate.Ready).freshness)
        assertEquals(Freshness.MAC_NOT_SHARING, (ModuleGates.from(st(available = false), null) as ModuleGate.Ready).freshness)
    }

    @Test
    fun waitingForFirstSync() {
        assertEquals(ModuleGate.WaitingFirstSync(true), ModuleGates.from(st(lastSync = null), null))
        assertEquals(ModuleGate.WaitingFirstSync(false), ModuleGates.from(st(online = false, lastSync = null), null))
    }

    @Test
    fun macIssues() {
        fun issue(available: Boolean = false, authorized: Boolean, reason: String?) =
            (ModuleGates.from(st(available = available, authorized = authorized, reason = reason, lastSync = null), null) as ModuleGate.NotOnMac).issue
        assertEquals(MacIssue.NOT_ENABLED, issue(authorized = false, reason = null))
        assertEquals(MacIssue.NOT_ENABLED, issue(authorized = false, reason = "disabled_on_mac"))
        assertEquals(MacIssue.PERMISSION_DENIED, issue(authorized = false, reason = "denied"))
        assertEquals(MacIssue.PERMISSION_DENIED, issue(authorized = false, reason = "something_new"))
        assertEquals(MacIssue.CONNECTOR_UPDATE_NEEDED, issue(authorized = false, reason = "usage_description_missing"))
        assertEquals(MacIssue.OTHER, issue(authorized = true, reason = "store_error"))
    }

    @Test
    fun connectorReasonsFromTheSwiftProvider() {
        // Exact values sent by bridge AppleModuleProvider.capability (docs/modules/APPLE_MODULES.md §1).
        fun issue(reason: String) =
            (ModuleGates.from(st(available = false, authorized = false, reason = reason, lastSync = null), null) as ModuleGate.NotOnMac).issue
        assertEquals(MacIssue.NOT_ENABLED, issue("not_enabled_on_mac"))
        for (r in listOf("permission_denied", "permission_restricted", "permission_write_only", "permission_not_requested")) {
            assertEquals(r, MacIssue.PERMISSION_DENIED, issue(r))
        }
        assertEquals(MacIssue.CONNECTOR_UPDATE_NEEDED, issue("usage_description_missing"))
    }

    @Test
    fun everyBlockingGateHasHonestText() {
        val gates = listOf(
            ModuleGate.NotPaired, ModuleGate.DisabledOnHub, ModuleGate.WaitingFirstSync(true), ModuleGate.WaitingFirstSync(false),
            ModuleGate.Failed("timeout"),
        ) + MacIssue.entries.map { ModuleGate.NotOnMac(it) }
        for (g in gates) {
            val t = ModuleTexts.gate(g, info)
            assertNotNull("$g needs a message", t)
            assertTrue(t!!.title.isNotBlank() && t.body.isNotBlank())
        }
        assertTrue(ModuleTexts.gate(ModuleGate.DisabledOnHub, info)!!.body.contains("CB_MODULES_ENABLED"))
        assertTrue(ModuleTexts.gate(ModuleGate.NotOnMac(MacIssue.NOT_ENABLED), info)!!.body.contains("module enable calendar"))
        assertNull(ModuleTexts.gate(ModuleGate.Ready(null, Freshness.LIVE), info))
        assertNull(ModuleTexts.gate(ModuleGate.Loading, info))
    }

    @Test
    fun freshnessBannerOnlyWhenBehind() {
        val now = 1_000_000_000L
        assertNull(ModuleTexts.freshness(ModuleGate.Ready(now, Freshness.LIVE), now))
        assertEquals("Your Mac is offline · last synced 2 min ago",
            ModuleTexts.freshness(ModuleGate.Ready(now - 120_000, Freshness.MAC_OFFLINE), now))
        assertTrue(ModuleTexts.freshness(ModuleGate.Ready(null, Freshness.MAC_NOT_SHARING), now)!!.contains("unknown"))
    }

    @Test
    fun parsesRfc3339Variants() {
        assertEquals(1_795_773_600_000, ModuleGates.parseInstantMs("2026-11-27T10:00:00Z"))
        assertEquals(1_795_773_600_123, ModuleGates.parseInstantMs("2026-11-27T10:00:00.123Z"))
        assertEquals(1_795_773_600_000, ModuleGates.parseInstantMs("2026-11-27T11:00:00+01:00"))
        assertNull(ModuleGates.parseInstantMs("yesterday"))
    }

    @Test
    fun hubColorParsing() {
        val fallback = androidx.compose.ui.graphics.Color.Red
        assertEquals(androidx.compose.ui.graphics.Color(0xFF1E88E5), hubColor("#1E88E5", fallback))
        assertEquals(fallback, hubColor("blue", fallback))
        assertEquals(fallback, hubColor(null, fallback))
        assertEquals(fallback, hubColor("#12345G", fallback))
    }
}
