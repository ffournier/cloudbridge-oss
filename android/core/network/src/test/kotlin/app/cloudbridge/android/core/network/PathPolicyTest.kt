// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure path-selection logic (docs/NETWORKING.md). Same vectors as the Mac connector's NetworkPathTests. */
class PathPolicyTest {
    private fun state(route: RouteKind, failures: Int = 0, lastSwitch: Long = 0, reachable: Boolean? = true) =
        PathDecisionState(route = route, directFailures = failures, lastSwitchAtMs = lastSwitch, fallbackReachable = reachable)

    @Test
    fun startPicksDirectWhenItWorks() {
        val n = PathPolicy.decide(PathDecisionState(), PathTrigger.START, ProbeOutcome.OK, null, 1_000)
        assertEquals(RouteKind.DIRECT, n.route)
        assertEquals("Direct (Wi-Fi)", HubPathStatus.of(n, "Wi-Fi", defaultIsVpn = true).label)
        assertNull("direct and healthy: event-driven only", PathPolicy.nextProbeDelayMs(n, 1_000))
    }

    @Test
    fun startFallsBackToVpnWhenDirectFails() {
        val s = PathDecisionState()
        assertTrue(PathPolicy.needsFallbackProbe(s, ProbeOutcome.FAILED, PathTrigger.START))
        val n = PathPolicy.decide(s, PathTrigger.START, ProbeOutcome.FAILED, ProbeOutcome.OK, 1_000)
        assertEquals(RouteKind.FALLBACK, n.route)
        assertEquals(HubPathStatus.Vpn(directBlocked = false), HubPathStatus.of(n, "Wi-Fi", defaultIsVpn = true))
        assertEquals("Twingate", HubPathStatus.of(n, null, defaultIsVpn = true).label)
        assertEquals(PathPolicy.FALLBACK_RECHECK_MS, PathPolicy.nextProbeDelayMs(n, 1_000))
    }

    @Test
    fun nothingWorksIsUnreachableAndRechecksSooner() {
        val n = PathPolicy.decide(PathDecisionState(), PathTrigger.START, ProbeOutcome.NOT_AVAILABLE, ProbeOutcome.FAILED, 0)
        assertEquals(HubPathStatus.Unreachable, HubPathStatus.of(n, null, defaultIsVpn = true))
        assertEquals(PathPolicy.UNREACHABLE_RECHECK_MS, PathPolicy.nextProbeDelayMs(n, 0))
    }

    @Test
    fun oneRequestFailureDoesNotLeaveDirect() {
        val s = state(RouteKind.DIRECT)
        assertFalse(PathPolicy.needsFallbackProbe(s, ProbeOutcome.FAILED, PathTrigger.REQUEST_FAILURE))
        val n = PathPolicy.decide(s, PathTrigger.REQUEST_FAILURE, ProbeOutcome.FAILED, null, 100_000)
        assertEquals(RouteKind.DIRECT, n.route)
        assertEquals(1, n.directFailures)
        assertEquals(PathPolicy.CONFIRM_DIRECT_FAILURE_MS, PathPolicy.nextProbeDelayMs(n, 100_000))
        assertTrue(PathPolicy.needsFallbackProbe(n, ProbeOutcome.FAILED, PathTrigger.PERIODIC))
        val m = PathPolicy.decide(n, PathTrigger.PERIODIC, ProbeOutcome.FAILED, ProbeOutcome.OK, 103_000)
        assertEquals(RouteKind.FALLBACK, m.route)
        assertEquals(103_000L, m.lastSwitchAtMs)
    }

    @Test
    fun transientFailureThenSuccessStaysDirect() {
        val n = PathPolicy.decide(state(RouteKind.DIRECT), PathTrigger.REQUEST_FAILURE, ProbeOutcome.FAILED, null, 100_000)
        val m = PathPolicy.decide(n, PathTrigger.PERIODIC, ProbeOutcome.OK, null, 103_000)
        assertEquals(RouteKind.DIRECT, m.route)
        assertEquals(0, m.directFailures)
        assertNull(PathPolicy.nextProbeDelayMs(m, 103_000))
    }

    @Test
    fun networkChangeOrLostNetworkLeavesDirectImmediately() {
        assertEquals(
            RouteKind.FALLBACK,
            PathPolicy.decide(state(RouteKind.DIRECT), PathTrigger.NETWORK_CHANGE, ProbeOutcome.FAILED, ProbeOutcome.OK, 5_000).route,
        )
        assertEquals(
            RouteKind.FALLBACK,
            PathPolicy.decide(state(RouteKind.DIRECT), PathTrigger.REQUEST_FAILURE, ProbeOutcome.NOT_AVAILABLE, ProbeOutcome.OK, 5_000).route,
        )
    }

    @Test
    fun bindDeniedLeavesDirectAndIsShown() {
        val n = PathPolicy.decide(state(RouteKind.DIRECT), PathTrigger.PERIODIC, ProbeOutcome.BIND_DENIED, ProbeOutcome.OK, 5_000)
        assertEquals(RouteKind.FALLBACK, n.route)
        assertTrue(n.directBlocked)
        assertEquals("Twingate (direct path blocked by the VPN)", HubPathStatus.of(n, null, defaultIsVpn = true).label)
    }

    @Test
    fun periodicReturnToDirectRespectsDwell() {
        val s = state(RouteKind.FALLBACK, failures = 2, lastSwitch = 100_000)
        val n = PathPolicy.decide(s, PathTrigger.PERIODIC, ProbeOutcome.OK, null, 130_000)
        assertEquals(RouteKind.FALLBACK, n.route)
        assertTrue(n.returnPending)
        assertEquals("re-probe when the dwell ends", 30_000L, PathPolicy.nextProbeDelayMs(n, 130_000))
        val m = PathPolicy.decide(n, PathTrigger.PERIODIC, ProbeOutcome.OK, null, 160_000)
        assertEquals(RouteKind.DIRECT, m.route)
        assertFalse(m.returnPending)
    }

    @Test
    fun networkChangeReturnsToDirectWithoutWaiting() {
        val s = state(RouteKind.FALLBACK, failures = 2, lastSwitch = 100_000)
        assertEquals(RouteKind.DIRECT, PathPolicy.decide(s, PathTrigger.NETWORK_CHANGE, ProbeOutcome.OK, null, 101_000).route)
    }

    @Test
    fun fallbackStaysWhileDirectStillFails() {
        val n = PathPolicy.decide(state(RouteKind.FALLBACK, failures = 2), PathTrigger.PERIODIC, ProbeOutcome.FAILED, ProbeOutcome.OK, 400_000)
        assertEquals(RouteKind.FALLBACK, n.route)
        assertEquals(3, n.directFailures)
        assertEquals(0L, n.lastSwitchAtMs)
    }

    @Test
    fun defaultRouteLabelWithoutVpn() {
        val n = PathPolicy.decide(PathDecisionState(), PathTrigger.START, ProbeOutcome.NOT_AVAILABLE, ProbeOutcome.OK, 0)
        assertEquals(HubPathStatus.DefaultRoute, HubPathStatus.of(n, null, defaultIsVpn = false))
        assertEquals(HubPathStatus.Checking, HubPathStatus.of(PathDecisionState(), null, defaultIsVpn = true))
    }
}
