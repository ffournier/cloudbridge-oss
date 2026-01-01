// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

// Network path selection between the direct LAN path and the default route (Twingate when its VPN is up).
// docs/NETWORKING.md describes the design. This file is pure logic, mirrored one-to-one by the Mac connector's
// NetworkPath.swift, so both clients behave identically and share the same test vectors.

/** Which transport carries hub requests. */
enum class RouteKind { DIRECT, FALLBACK }

/** Why an evaluation runs. [START] and [NETWORK_CHANGE] are "forced": they may switch immediately. */
enum class PathTrigger(val rank: Int) { PERIODIC(0), REQUEST_FAILURE(1), NETWORK_CHANGE(2), START(3) }

/** Result of one pinned-TLS `GET /healthz` probe. */
enum class ProbeOutcome {
    OK,
    FAILED,

    /** The OS refused to bind the socket to the physical network (VPN that does not allow bypass). */
    BIND_DENIED,

    /** No physical (non-VPN) network to try. */
    NOT_AVAILABLE,
}

data class PathDecisionState(
    val route: RouteKind = RouteKind.FALLBACK,
    /** Result of the last fallback probe; null until one ran. */
    val fallbackReachable: Boolean? = null,
    /** Consecutive failed direct probes. */
    val directFailures: Int = 0,
    /** Time of the last route switch (ms; only differences are used). */
    val lastSwitchAtMs: Long = Long.MIN_VALUE / 2,
    /** The last direct probe was refused by the OS (VPN does not allow bypass). */
    val directBlocked: Boolean = false,
    /** Direct works again but the minimum dwell time keeps us on the fallback for now. */
    val returnPending: Boolean = false,
)

object PathPolicy {
    /** Leave the direct path only after this many consecutive failed probes (unless forced or no network). */
    const val LEAVE_DIRECT_AFTER_FAILURES = 2

    /** Minimum time between two unforced route switches (anti-flapping). */
    const val MIN_DWELL_MS = 60_000L

    /** After a first direct failure, re-probe this soon to confirm. */
    const val CONFIRM_DIRECT_FAILURE_MS = 3_000L

    /** While on a working fallback, try the direct path again this often. */
    const val FALLBACK_RECHECK_MS = 5 * 60_000L

    /** While nothing works, re-probe this often. */
    const val UNREACHABLE_RECHECK_MS = 60_000L

    /** Direct probe timeout (connect + TLS + response): one LAN hop, so short. */
    const val PROBE_TIMEOUT_MS = 1_500L

    /** Fallback probe timeout: Twingate goes through a relay, so allow more. Only decides the status label. */
    const val FALLBACK_PROBE_TIMEOUT_MS = 5_000L

    /** [fallback] is null when it was not probed in this evaluation. */
    fun decide(
        s: PathDecisionState,
        trigger: PathTrigger,
        direct: ProbeOutcome,
        fallback: ProbeOutcome?,
        nowMs: Long,
    ): PathDecisionState {
        val forced = trigger == PathTrigger.START || trigger == PathTrigger.NETWORK_CHANGE
        val reachable = if (fallback != null) fallback == ProbeOutcome.OK else s.fallbackReachable
        if (direct == ProbeOutcome.OK) {
            val base = s.copy(fallbackReachable = reachable, directFailures = 0, directBlocked = false)
            return when {
                s.route == RouteKind.DIRECT -> base.copy(returnPending = false)
                forced || nowMs - s.lastSwitchAtMs >= MIN_DWELL_MS ->
                    base.copy(route = RouteKind.DIRECT, lastSwitchAtMs = nowMs, returnPending = false)
                else -> base.copy(returnPending = true)
            }
        }
        val failures = s.directFailures + 1
        val blocked = direct == ProbeOutcome.BIND_DENIED
        val n = s.copy(fallbackReachable = reachable, directFailures = failures, directBlocked = blocked, returnPending = false)
        if (s.route == RouteKind.DIRECT) {
            val leave = direct == ProbeOutcome.NOT_AVAILABLE || blocked || forced || failures >= LEAVE_DIRECT_AFTER_FAILURES
            if (leave) return n.copy(route = RouteKind.FALLBACK, lastSwitchAtMs = nowMs)
        }
        return n
    }

    /** When to probe again without an external event; null = only on events (network change, request failure). */
    fun nextProbeDelayMs(s: PathDecisionState, nowMs: Long): Long? = when (s.route) {
        RouteKind.DIRECT -> if (s.directFailures > 0) CONFIRM_DIRECT_FAILURE_MS else null
        RouteKind.FALLBACK -> {
            val base = if (s.fallbackReachable == false) UNREACHABLE_RECHECK_MS else FALLBACK_RECHECK_MS
            if (s.returnPending) maxOf(0L, minOf(base, s.lastSwitchAtMs + MIN_DWELL_MS - nowMs)) else base
        }
    }

    /** Whether the fallback must be probed in this evaluation (so the status can say Twingate or Unreachable). */
    fun needsFallbackProbe(s: PathDecisionState, direct: ProbeOutcome, trigger: PathTrigger): Boolean {
        if (direct == ProbeOutcome.OK) return false
        // Still on direct after a first failure: confirm direct before spending a fallback probe.
        return decide(s, trigger, direct, null, Long.MAX_VALUE / 2).route == RouteKind.FALLBACK
    }
}

/** What the user sees on the Dashboard and in Settings. */
sealed interface HubPathStatus {
    val label: String

    data object Checking : HubPathStatus {
        override val label = "Checking…"
    }

    /** [via] is the physical network type, e.g. "Wi-Fi" or "Ethernet". */
    data class Direct(val via: String) : HubPathStatus {
        override val label get() = "Direct ($via)"
    }

    data class Vpn(val directBlocked: Boolean) : HubPathStatus {
        override val label get() = if (directBlocked) "Twingate (direct path blocked by the VPN)" else "Twingate"
    }

    data object DefaultRoute : HubPathStatus {
        override val label = "Default network"
    }

    data object Unreachable : HubPathStatus {
        override val label = "Unreachable"
    }

    companion object {
        fun of(s: PathDecisionState, directLabel: String?, defaultIsVpn: Boolean): HubPathStatus = when (s.route) {
            RouteKind.DIRECT -> Direct(directLabel ?: "LAN")
            RouteKind.FALLBACK -> when (s.fallbackReachable) {
                null -> Checking
                false -> Unreachable
                true -> if (defaultIsVpn) Vpn(s.directBlocked) else DefaultRoute
            }
        }
    }
}
