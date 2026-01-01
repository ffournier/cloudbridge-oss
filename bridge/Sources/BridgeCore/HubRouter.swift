// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Network

/// Chooses how the connector reaches the hub: directly over the physical LAN interface, or over the default route
/// (Twingate when its client is connected). See docs/NETWORKING.md.
///
/// - The direct candidate is the first Wi-Fi/Ethernet interface (tunnel, loopback and cellular interfaces are
///   excluded). If the default route to the hub already uses that kind of interface, "direct" is plain URLSession;
///   if it goes through a tunnel (utun), "direct" goes through `DirectRelay`, pinned to the physical interface.
/// - Probe: pinned-TLS `GET /healthz` (unauthenticated, no token is ever sent), 1.5 s for direct.
/// - Re-probe on network changes (NWPathMonitor), on transport failures reported by HubClient, and periodically
///   while on the fallback, with the hysteresis of `PathPolicy`.
/// Logs one line per status change, with no identifiers or secrets.
public final class HubRouter: @unchecked Sendable {
    public let baseURL: URL
    private let hubHost: String
    private let hubPort: UInt16
    private let anchor: SecCertificate
    private let log: (String) -> Void
    private let queue = DispatchQueue(label: "cloudbridge.router")
    private let lock = NSLock()

    // State (guarded by lock)
    private var state = PathDecisionState()
    private var status: PathStatus = .checking
    private var physical: NWInterface?
    private var defaultViaTunnel: Bool?
    private var relay: DirectRelay?
    private var relayPort: UInt16?
    private var relayInterfaceName: String?
    private var useRelayForDirect = false
    private var evaluating = false
    private var rerun: PathTrigger?
    private var scheduledEvent: DispatchWorkItem?
    private var scheduledPeriodic: DispatchWorkItem?
    private var lastEvaluationEndMs: Int64 = Int64.min / 2
    private var routeObservers: [() -> Void] = []
    private var monitors: [NWPathMonitor] = []
    private var started = false

    public init(baseURL: URL, caDER: Data, log: @escaping (String) -> Void) throws {
        guard let cert = CertificateUtil.certificate(caDER) else { throw HubError.badCertificate }
        guard let host = baseURL.host, let port = UInt16(exactly: baseURL.port ?? 443) else {
            throw HubError.transport("hub URL has no host")
        }
        self.baseURL = baseURL
        self.hubHost = host
        self.hubPort = port
        self.anchor = cert
        self.log = log
    }

    /// The base URL requests must use right now.
    public var effectiveBaseURL: URL {
        lock.withLock {
            if state.route == .direct, useRelayForDirect, let p = relayPort {
                return URL(string: "https://127.0.0.1:\(p)")!
            }
            return baseURL
        }
    }

    public var currentStatus: PathStatus { lock.withLock { status } }

    /// Waits (bounded) for the first decision, so the connector's first requests don't sit on a dead tunnel route
    /// for a full request timeout. Returns as soon as the status is no longer "checking". The bound covers the
    /// documented worst case of one evaluation (review L3): 1 s start debounce + 1 s tunnel check + 1.5 s plain probe
    /// + relay start + 1.5 s relay probe + 5 s fallback probe ≈ 10 s.
    public static let initialSelectionWorstCaseSeconds: Double = 11

    public func awaitInitialSelection(maxSeconds: Double = HubRouter.initialSelectionWorstCaseSeconds) async {
        let deadline = Date().addingTimeInterval(maxSeconds)
        while currentStatus == .checking && Date() < deadline {
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
    }

    /// Called (on a background queue) whenever the effective route changes.
    public func onRouteChange(_ f: @escaping () -> Void) { lock.withLock { routeObservers.append(f) } }

    public func start() {
        let first = lock.withLock { () -> Bool in
            if started { return false }
            started = true; return true
        }
        guard first else { return }
        let phys = NWPathMonitor(prohibitedInterfaceTypes: [.other, .loopback, .cellular])
        phys.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let iface = path.availableInterfaces.first { $0.type == .wiredEthernet || $0.type == .wifi }
            let changed = self.lock.withLock { () -> Bool in
                let old = self.physical?.name
                self.physical = iface
                return old != iface?.name
            }
            if changed { self.schedule(.networkChange, afterMs: 1_000) }
        }
        let all = NWPathMonitor()
        all.pathUpdateHandler = { [weak self] _ in self?.schedule(.networkChange, afterMs: 1_000) }
        lock.withLock { monitors = [phys, all] }
        phys.start(queue: queue)
        all.start(queue: queue)
        schedule(.start, afterMs: 0)
    }

    /// HubClient reports transport failures (timeouts, refused or lost connections, TLS failures).
    public func reportTransportFailure(_ error: Error) {
        guard Self.isTransportFailure(error) else { return }
        let now = Self.nowMs()
        let tooSoon = lock.withLock { now - lastEvaluationEndMs < 2_000 }
        if !tooSoon { schedule(.requestFailure, afterMs: 0) }
    }

    static func isTransportFailure(_ error: Error) -> Bool {
        guard let u = error as? URLError else { return false }
        switch u.code {
        case .timedOut, .cannotConnectToHost, .networkConnectionLost, .notConnectedToInternet, .cannotFindHost,
             .secureConnectionFailed, .dnsLookupFailed, .internationalRoamingOff, .dataNotAllowed:
            return true
        default:
            return false
        }
    }

    // MARK: Scheduling

    /// Events (network change, request failure, start) are debounced among themselves; the periodic timer is kept
    /// separately, so scheduling the next periodic probe never drops a pending event.
    private func schedule(_ trigger: PathTrigger, afterMs: Int64) {
        let item = DispatchWorkItem { [weak self] in self?.kick(trigger) }
        lock.withLock {
            if trigger == .periodic {
                scheduledPeriodic?.cancel(); scheduledPeriodic = item
            } else {
                scheduledEvent?.cancel(); scheduledEvent = item
                scheduledPeriodic?.cancel(); scheduledPeriodic = nil
            }
        }
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(max(0, afterMs))), execute: item)
    }

    private func kick(_ trigger: PathTrigger) {
        let go = lock.withLock { () -> Bool in
            if evaluating { rerun = Self.stronger(rerun, trigger); return false }
            evaluating = true; return true
        }
        guard go else { return }
        Task { await self.evaluateLoop(trigger) }
    }

    static func stronger(_ a: PathTrigger?, _ b: PathTrigger) -> PathTrigger {
        func rank(_ t: PathTrigger) -> Int {
            switch t { case .start: return 3; case .networkChange: return 2; case .requestFailure: return 1; case .periodic: return 0 }
        }
        guard let a else { return b }
        return rank(a) >= rank(b) ? a : b
    }

    private func evaluateLoop(_ first: PathTrigger) async {
        var trigger: PathTrigger? = first
        while let t = trigger {
            await evaluate(t)
            trigger = lock.withLock { () -> PathTrigger? in
                let r = rerun; rerun = nil
                if r == nil { evaluating = false }
                return r
            }
        }
    }

    // MARK: Evaluation

    private func evaluate(_ trigger: PathTrigger) async {
        let iface = lock.withLock { physical }
        let tunnel = await defaultRouteUsesTunnel()
        var directLabel: String?
        var relayNeeded = false
        var directOutcome: ProbeOutcome = .notAvailable
        if let iface {
            directLabel = "\(Self.typeLabel(iface.type)) \(iface.name)"
            if tunnel == false {
                // The system already routes the hub over a physical interface: plain URLSession is the direct path.
                directOutcome = await probe(base: baseURL, timeoutMs: PathPolicy.probeTimeoutMs)
            }
            if directOutcome != .ok {
                // Tunnel route (or unknown, or the plain route failed): try the relay pinned to the interface.
                if let port = await ensureRelay(on: iface) {
                    directOutcome = await probe(base: URL(string: "https://127.0.0.1:\(port)")!, timeoutMs: PathPolicy.probeTimeoutMs)
                    relayNeeded = directOutcome == .ok
                } else {
                    directOutcome = .failed
                }
            } else {
                stopRelay()
            }
        } else {
            stopRelay()
        }
        let snapshot = lock.withLock { state }
        var fallbackOutcome: ProbeOutcome?
        if PathPolicy.needsFallbackProbe(snapshot, direct: directOutcome, trigger: trigger) {
            fallbackOutcome = await probe(base: baseURL, timeoutMs: PathPolicy.fallbackProbeTimeoutMs)
        }
        let now = Self.nowMs()
        let (changedRoute, newStatus, oldStatus, next) = lock.withLock { () -> (Bool, PathStatus, PathStatus, Int64?) in
            let before = state
            let wasRelay = useRelayForDirect
            state = PathPolicy.decide(state, trigger: trigger, direct: directOutcome, fallback: fallbackOutcome, nowMs: now)
            defaultViaTunnel = tunnel
            // Only a successful direct probe decides plain vs relay; during a confirm window keep what worked.
            if state.route == .direct && directOutcome == .ok { useRelayForDirect = relayNeeded }
            let old = status
            // Review L4: "Direct" is claimed only for a path known to be physical: the plain route when the tunnel
            // check said "not a tunnel", or the relay pinned to the interface. When the check is inconclusive, a
            // plain-route success is the fallback and is labelled "Default route" (defaultIsVPN false), never Direct.
            status = PathStatus.of(state, directLabel: directLabel, defaultIsVPN: tunnel ?? false)
            lastEvaluationEndMs = Self.nowMs()
            let changed = before.route != state.route || (state.route == .direct && wasRelay != useRelayForDirect)
            return (changed, status, old, PathPolicy.nextProbeDelayMs(state, nowMs: now))
        }
        if newStatus != oldStatus { log("network path: \(newStatus.label)") }
        if changedRoute {
            let observers = lock.withLock { routeObservers }
            observers.forEach { $0() }
        }
        if let next { schedule(.periodic, afterMs: next) }
    }

    static func typeLabel(_ t: NWInterface.InterfaceType) -> String {
        switch t {
        case .wifi: return "Wi-Fi"
        case .wiredEthernet: return "Ethernet"
        default: return "LAN"
        }
    }

    /// Whether the system's own route to the hub goes through a tunnel interface (utun = `.other`). nil = unknown.
    private func defaultRouteUsesTunnel() async -> Bool? {
        guard let port = NWEndpoint.Port(rawValue: hubPort) else { return nil }
        let c = NWConnection(host: NWEndpoint.Host(hubHost), port: port, using: .tcp)
        let result = await withCheckedContinuation { (cont: CheckedContinuation<Bool?, Never>) in
            let once = ResumeOnce(cont)
            // The connection's path is evaluated for this destination, so it reflects split-tunnel routes: the first
            // interface is the one the system would use to reach the hub.
            let decide: (NWPath?) -> Void = { p in
                guard let first = p?.availableInterfaces.first else { return }
                once.resume(first.type == .other)
            }
            c.pathUpdateHandler = { decide($0) }
            c.stateUpdateHandler = { state in
                switch state {
                case .preparing, .ready, .waiting: decide(c.currentPath)
                case .failed, .cancelled: once.resume(nil)
                default: break
                }
            }
            c.start(queue: queue)
            queue.asyncAfter(deadline: .now() + .seconds(1)) { once.resume(nil) }
        }
        c.cancel()
        return result
    }

    /// A cached relay port is reused only for the same interface and only while its listener is alive (review M2).
    static func reusablePort(relay: DirectRelay?, port: UInt16?, relayInterface: String?, wanted: String) -> UInt16? {
        guard let relay, let port, relayInterface == wanted, relay.isAlive else { return nil }
        return port
    }

    private func ensureRelay(on iface: NWInterface) async -> UInt16? {
        let existing = lock.withLock {
            Self.reusablePort(relay: relay, port: relayPort, relayInterface: relayInterfaceName, wanted: iface.name)
        }
        if let existing { return existing }
        stopRelay()
        let r = DirectRelay(host: hubHost, port: hubPort, interface: iface)
        r.setOnFailure { [weak self, weak r] in
            guard let self, let r else { return }
            self.relayDied(r)
        }
        do {
            let port = try await r.start()
            lock.withLock { relay = r; relayPort = port; relayInterfaceName = iface.name }
            return port
        } catch {
            r.stop()
            log("network path: direct relay could not start (\(Connector.errorKey(error)))")
            return nil
        }
    }

    /// The relay's listener died after it was ready: forget it (so its port is never handed out again) and
    /// re-evaluate at once. Until then requests use the default route.
    private func relayDied(_ r: DirectRelay) {
        let wasCurrent = lock.withLock { () -> Bool in
            guard relay === r else { return false }
            relay = nil; relayPort = nil; relayInterfaceName = nil
            if state.route == .direct && useRelayForDirect { useRelayForDirect = false }
            return true
        }
        guard wasCurrent else { return }
        log("network path: direct relay stopped unexpectedly; re-checking")
        schedule(.networkChange, afterMs: 0)
    }

    private func stopRelay() {
        let r = lock.withLock { () -> DirectRelay? in
            let r = relay; relay = nil; relayPort = nil; relayInterfaceName = nil
            if useRelayForDirect && state.route == .direct { useRelayForDirect = false }
            return r
        }
        r?.stop()
    }

    /// Pinned-TLS GET /healthz. Same trust as HubClient: the pinned CA only, and the hub's real address as the
    /// expected identity even when connecting through the loopback relay.
    func probe(base: URL, timeoutMs: Int64) async -> ProbeOutcome {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = TimeInterval(timeoutMs) / 1000
        cfg.timeoutIntervalForResource = TimeInterval(timeoutMs) / 1000 + 1
        cfg.tlsMinimumSupportedProtocolVersion = .TLSv12
        cfg.waitsForConnectivity = false
        let s = URLSession(configuration: cfg, delegate: TrustDelegate(anchor: anchor, expectedHost: hubHost), delegateQueue: nil)
        defer { s.invalidateAndCancel() }
        var r = URLRequest(url: base.appendingPathComponent("healthz"))
        r.timeoutInterval = TimeInterval(timeoutMs) / 1000
        do {
            let (data, resp) = try await s.data(for: r)
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else { return .failed }
            return String(decoding: data.prefix(64), as: UTF8.self).contains("\"ok\"") ? .ok : .failed
        } catch {
            return .failed
        }
    }

    static func nowMs() -> Int64 { Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000) }
}
