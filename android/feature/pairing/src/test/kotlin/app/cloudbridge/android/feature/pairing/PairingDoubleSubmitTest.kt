// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.pairing

import app.cloudbridge.android.core.data.PairingFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression: a double tap on Pair (the button stayed enabled while the request was in flight) sent two
 * pairings with the same one-time code. Only one submission may be accepted until the outcome is known.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingDoubleSubmitTest {
    private val dispatcher = StandardTestDispatcher()
    private val fp = "0123456789abcdef".repeat(4)
    private val link = "cloudbridge://pair?v=1&host=10.0.0.10&port=8640&code=ABCD1234EF&ca=$fp"

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class GatedPairer : Pairer {
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        var failWith: Exception? = null
        override suspend fun pair(info: app.cloudbridge.android.core.network.PairingInfo, clientName: String, appVersion: String) {
            calls++
            gate.await()
            failWith?.let { throw it }
        }
    }

    @Test
    fun doubleTap_sendsOnePairing() = runTest(dispatcher) {
        val pairer = GatedPairer()
        val vm = PairingViewModel(pairer, "Phone", "0.2.1")
        vm.onScanned(link)
        assertNotNull(vm.state.value.pending)
        vm.confirm("89abcdef")
        vm.confirm("89abcdef") // second tap while the first is in flight
        advanceUntilIdle()
        vm.confirm("89abcdef") // IME action while still in flight
        advanceUntilIdle()
        assertEquals(1, pairer.calls)
        assertTrue(vm.state.value.busy)
        vm.cancelPending() // dismissing the dialog mid-flight is ignored
        assertNotNull(vm.state.value.pending)
        pairer.gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.state.value.paired)
        assertFalse(vm.state.value.busy)
        assertEquals(1, pairer.calls)
    }

    @Test
    fun afterAFailure_aNewAttemptIsAllowed() = runTest(dispatcher) {
        val pairer = GatedPairer().apply { failWith = PairingFailure.CodeRejected(); gate.complete(Unit) }
        val vm = PairingViewModel(pairer, "Phone", "0.2.1")
        vm.onScanned(link)
        vm.confirm("89abcdef")
        advanceUntilIdle()
        assertFalse(vm.state.value.busy)
        assertNotNull(vm.state.value.error)
        assertNull(vm.state.value.pending)
        vm.dismissError()
        vm.onScanned(link)
        vm.confirm("89abcdef")
        advanceUntilIdle()
        assertEquals(2, pairer.calls)
    }

    @Test
    fun repositoryRefusal_resetsBusy_andSaysPairingIsInProgress() = runTest(dispatcher) {
        val pairer = GatedPairer().apply { failWith = PairingFailure.InProgress(); gate.complete(Unit) }
        val vm = PairingViewModel(pairer, "Phone", "0.2.1")
        vm.onScanned(link)
        vm.confirm("89abcdef")
        advanceUntilIdle()
        assertFalse(vm.state.value.busy)
        assertTrue(vm.state.value.error!!.startsWith("Pairing already in progress"))
    }

    @Test
    fun wrongSuffix_isNotSubmitted() = runTest(dispatcher) {
        val pairer = GatedPairer()
        val vm = PairingViewModel(pairer, "Phone", "0.2.1")
        vm.onScanned(link)
        vm.confirm("00000000")
        advanceUntilIdle()
        assertEquals(0, pairer.calls)
        assertFalse(vm.state.value.busy)
    }
}
