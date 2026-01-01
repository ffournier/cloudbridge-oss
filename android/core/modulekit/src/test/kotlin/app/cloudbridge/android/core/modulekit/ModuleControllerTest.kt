// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModuleControllerTest {
    private class FakeApi : ModuleBaseApi {
        val states = ArrayDeque<ModuleStateDto>()
        var last: ModuleStateDto = state("2026-11-27T10:00:00Z")
        var stateError: Throwable? = null
        var refreshOutcome: RefreshOutcome = RefreshOutcome.Started
        var refreshCalls = 0
        override suspend fun state(): ModuleStateDto {
            stateError?.let { throw it }
            if (states.isNotEmpty()) last = states.removeFirst()
            return last
        }
        override suspend fun refresh(): RefreshOutcome { refreshCalls++; return refreshOutcome }
    }

    companion object {
        fun state(lastSync: String?, enabled: Boolean = true, online: Boolean = true) =
            ModuleStateDto("calendar", enabled, ModuleConnectorState(online, true, true, null), lastSync)
    }

    private class Harness(scope: TestScope, val api: FakeApi = FakeApi(), var loadError: Throwable? = null) {
        var loads = 0
        var clears = 0
        val controller = ModuleController(
            api = api,
            scope = scope.backgroundScope,
            loadData = { loadError?.let { throw it }; loads++ },
            clearData = { clears++ },
            refreshPollsMs = listOf(1_000L, 2_000L),
        )
    }

    @Test
    fun readyLoadsData() = runTest(StandardTestDispatcher()) {
        val h = Harness(this)
        h.controller.load()
        runCurrent()
        assertTrue(h.controller.gate.value is ModuleGate.Ready)
        assertEquals(1, h.loads)
        assertEquals(0, h.clears)
    }

    @Test
    fun disabledNeverLoadsAndClears() = runTest(StandardTestDispatcher()) {
        val h = Harness(this)
        h.api.last = state(null, enabled = false)
        h.controller.load()
        runCurrent()
        assertEquals(ModuleGate.DisabledOnHub, h.controller.gate.value)
        assertEquals(0, h.loads)
        assertEquals(1, h.clears)
    }

    @Test
    fun dataRoute409SwitchesToDisabled() = runTest(StandardTestDispatcher()) {
        val h = Harness(this, loadError = HubHttpException(409, "module_disabled", "off", null))
        h.controller.load()
        runCurrent()
        assertEquals(ModuleGate.DisabledOnHub, h.controller.gate.value)
        assertTrue(h.clears >= 1)
    }

    @Test
    fun otherDataErrorKeepsGateAndShowsMessage() = runTest(StandardTestDispatcher()) {
        val h = Harness(this, loadError = RuntimeException("timeout"))
        h.controller.load()
        runCurrent()
        assertTrue(h.controller.gate.value is ModuleGate.Ready)
        assertEquals("Couldn't load: timeout", h.controller.message.value)
        h.controller.consumeMessage()
        assertNull(h.controller.message.value)
    }

    @Test
    fun refreshPollsUntilANewerSyncLands() = runTest(StandardTestDispatcher()) {
        val h = Harness(this)
        h.controller.load()
        runCurrent()
        h.api.states.addAll(listOf(state("2026-11-27T10:00:00Z"), state("2026-11-27T10:05:00Z")))
        h.controller.refresh()
        runCurrent()
        assertTrue(h.controller.refreshing.value)
        advanceTimeBy(1_001)
        assertEquals(2, h.loads) // first poll: same sync, data reloaded anyway
        assertTrue(h.controller.refreshing.value)
        advanceTimeBy(2_001)
        assertEquals(3, h.loads)
        assertFalse(h.controller.refreshing.value)
        assertNull(h.controller.message.value)
        assertEquals(1, h.api.refreshCalls)
    }

    @Test
    fun refreshWithoutNewSyncSaysSo() = runTest(StandardTestDispatcher()) {
        val h = Harness(this)
        h.controller.load()
        runCurrent()
        h.controller.refresh()
        settle()
        assertFalse(h.controller.refreshing.value)
        assertTrue(h.controller.message.value!!.contains("still syncing"))
    }

    @Test
    fun refreshWhenMacUnavailableOrDisabled() = runTest(StandardTestDispatcher()) {
        val h = Harness(this)
        h.controller.load()
        runCurrent()
        h.api.refreshOutcome = RefreshOutcome.ConnectorUnavailable
        h.controller.refresh()
        settle()
        assertTrue(h.controller.message.value!!.contains("isn't sharing"))
        assertTrue(h.controller.gate.value is ModuleGate.Ready)

        h.api.refreshOutcome = RefreshOutcome.DisabledOnHub
        h.controller.refresh()
        settle()
        assertEquals(ModuleGate.DisabledOnHub, h.controller.gate.value)
    }

    /** backgroundScope work is not covered by advanceUntilIdle: move virtual time past every poll instead. */
    private fun TestScope.settle() {
        advanceTimeBy(60_000)
        runCurrent()
    }

    @Test
    fun stateErrorBecomesFailedAndClears() = runTest(StandardTestDispatcher()) {
        val h = Harness(this)
        h.api.stateError = java.io.IOException("unreachable")
        h.controller.load()
        runCurrent()
        assertEquals(ModuleGate.Failed("unreachable"), h.controller.gate.value)
        assertEquals(1, h.clears)
    }
}
