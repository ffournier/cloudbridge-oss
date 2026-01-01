// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

// Network path selection between the direct LAN path and the default route (Twingate when its VPN is up).
// docs/NETWORKING.md describes the design. This file is pure logic, mirrored one-to-one by the Android app's
// `PathPolicy` (core/network HubPath.kt), so both clients behave identically and share the same test vectors.

/// Which transport carries hub requests.
public enum RouteKind: String, Sendable { case direct, fallback }

/// Why an evaluation runs. `start` and `networkChange` are "forced": they may switch immediately.
public enum PathTrigger: String, Sendable { case start, networkChange, requestFailure, periodic }

/// Result of one pinned-TLS `GET /healthz` probe.
public enum ProbeOutcome: String, Sendable {
    case ok
    case failed
    /// The OS refused to bind the socket to the physical network (Android VPN without `allowBypass`).
    case bindDenied
    /// No physical (non-VPN) network to try.
    case notAvailable
}

public struct PathDecisionState: Equatable, Sendable {
    public var route: RouteKind = .fallback
    /// Result of the last fallback probe; nil until one ran.
    public var fallbackReachable: Bool? = nil
    /// Consecutive failed direct probes.
    public var directFailures: Int = 0
    /// Time of the last route switch (ms, monotonic or wall: only differences are used).
    public var lastSwitchAtMs: Int64 = Int64.min / 2
    /// The last direct probe was refused by the OS (VPN does not allow bypass).
    public var directBlocked: Bool = false
    /// Direct works again but the minimum dwell time keeps us on the fallback for now.
    public var returnPending: Bool = false
    public init() {}
}

public enum PathPolicy {
    /// Leave the direct path only after this many consecutive failed probes (unless forced or no network).
    public static let leaveDirectAfterFailures = 2
    /// Minimum time between two unforced route switches (anti-flapping).
    public static let minDwellMs: Int64 = 60_000
    /// After a first direct failure, re-probe this soon to confirm.
    public static let confirmDirectFailureMs: Int64 = 3_000
    /// While on a working fallback, try the direct path again this often.
    public static let fallbackRecheckMs: Int64 = 5 * 60_000
    /// While nothing works, re-probe this often.
    public static let unreachableRecheckMs: Int64 = 60_000
    /// Direct probe timeout (connect + TLS + response): one LAN hop, so short.
    public static let probeTimeoutMs: Int64 = 1_500
    /// Fallback probe timeout: Twingate goes through a relay, so allow more. Only decides the status label.
    public static let fallbackProbeTimeoutMs: Int64 = 5_000

    /// `fallback` is nil when it was not probed in this evaluation.
    public static func decide(_ s: PathDecisionState, trigger: PathTrigger, direct: ProbeOutcome,
                              fallback: ProbeOutcome?, nowMs: Int64) -> PathDecisionState {
        let forced = trigger == .start || trigger == .networkChange
        var n = s
        if let fallback { n.fallbackReachable = fallback == .ok }
        if direct == .ok {
            n.directFailures = 0
            n.directBlocked = false
            if s.route == .direct { n.returnPending = false; return n }
            if forced || nowMs - s.lastSwitchAtMs >= minDwellMs {
                n.route = .direct; n.lastSwitchAtMs = nowMs; n.returnPending = false
            } else {
                n.returnPending = true
            }
            return n
        }
        n.directFailures = s.directFailures + 1
        n.directBlocked = direct == .bindDenied
        n.returnPending = false
        if s.route == .direct {
            let leave = direct == .notAvailable || direct == .bindDenied || forced
                || n.directFailures >= leaveDirectAfterFailures
            if leave { n.route = .fallback; n.lastSwitchAtMs = nowMs }
        }
        return n
    }

    /// When to probe again without an external event; nil = only on events (network change, request failure).
    public static func nextProbeDelayMs(_ s: PathDecisionState, nowMs: Int64) -> Int64? {
        switch s.route {
        case .direct:
            return s.directFailures > 0 ? confirmDirectFailureMs : nil
        case .fallback:
            let base = s.fallbackReachable == false ? unreachableRecheckMs : fallbackRecheckMs
            if s.returnPending { return max(0, min(base, s.lastSwitchAtMs + minDwellMs - nowMs)) }
            return base
        }
    }

    /// Whether the fallback must be probed in this evaluation (so the status can say Twingate or Unreachable).
    public static func needsFallbackProbe(_ s: PathDecisionState, direct: ProbeOutcome, trigger: PathTrigger) -> Bool {
        if direct == .ok { return false }
        // Still on direct after a first failure: confirm direct before spending a fallback probe.
        let next = decide(s, trigger: trigger, direct: direct, fallback: nil, nowMs: Int64.max / 2)
        return next.route == .fallback
    }
}

/// What the user sees.
public enum PathStatus: Equatable, Sendable {
    case checking
    case direct(String)          // e.g. "Wi-Fi en0"
    case vpn(directBlocked: Bool)
    case defaultRoute
    case unreachable

    public var label: String {
        switch self {
        case .checking: return "Checking"
        case .direct(let via): return "Direct (\(via))"
        case .vpn(let blocked): return blocked ? "Twingate (direct path blocked by the VPN)" : "Twingate"
        case .defaultRoute: return "Default route"
        case .unreachable: return "Unreachable"
        }
    }

    public static func of(_ s: PathDecisionState, directLabel: String?, defaultIsVPN: Bool) -> PathStatus {
        switch s.route {
        case .direct: return .direct(directLabel ?? "LAN")
        case .fallback:
            switch s.fallbackReachable {
            case nil: return .checking
            case false?: return .unreachable
            case true?: return defaultIsVPN ? .vpn(directBlocked: s.directBlocked) : .defaultRoute
            }
        }
    }
}
