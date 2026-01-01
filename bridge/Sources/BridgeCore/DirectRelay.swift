// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Network

/// Loopback-only TCP relay that reaches the hub over one physical interface, whatever the routing table says.
///
/// Why: URLSession always follows the routing table. When the Twingate client is connected at home it routes the
/// hub's address through its tunnel interface (utun), and that path fails, although the hub is one hop away on the
/// LAN. Network.framework can pin a connection to an interface (`requiredInterface`), URLSession cannot. The relay
/// accepts connections on 127.0.0.1 only and copies bytes to and from `hub:port` over a connection pinned to the
/// chosen interface. TLS stays end to end between URLSession and the hub: the relay never sees plaintext, holds no
/// key or token, and can only reach the one configured hub address. HubClient validates the hub certificate against
/// the pinned CA and the hub's real address exactly as on the direct route (docs/NETWORKING.md).
///
/// Resource limits (security review M1): at most `maxSessions` concurrent connections (more are refused), the
/// upstream connection is opened only after the first inbound bytes arrive, and a session with no traffic in either
/// direction for `idleTimeout` (also covering a client that connects and never sends) is closed on both sides.
final class DirectRelay: @unchecked Sendable {
    static let defaultMaxSessions = 64
    static let defaultIdleTimeout: TimeInterval = 90

    let upstreamHost: NWEndpoint.Host
    let upstreamPort: NWEndpoint.Port
    /// nil = no interface pinning (tests only).
    let interface: NWInterface?
    let maxSessions: Int
    let idleTimeout: TimeInterval
    private let queue = DispatchQueue(label: "cloudbridge.relay")
    private let lock = NSLock()
    private var listener: NWListener?
    private var sessions: [ObjectIdentifier: RelaySession] = [:]
    private var stopped = false
    private var alive = false
    private var onFailure: (() -> Void)?

    init(host: String, port: UInt16, interface: NWInterface?,
         maxSessions: Int = DirectRelay.defaultMaxSessions, idleTimeout: TimeInterval = DirectRelay.defaultIdleTimeout) {
        upstreamHost = NWEndpoint.Host(host)
        upstreamPort = NWEndpoint.Port(rawValue: port) ?? 443
        self.interface = interface
        self.maxSessions = maxSessions
        self.idleTimeout = idleTimeout
    }

    /// True while the listener is up (ready and neither failed, cancelled nor stopped).
    var isAlive: Bool { lock.withLock { alive && !stopped } }

    /// Number of open relayed connections (tests and diagnostics).
    var sessionCount: Int { lock.withLock { sessions.count } }

    /// Called once if the listener fails or is cancelled after it became ready, other than through `stop()`
    /// (security review M2): the owner must drop this relay and re-evaluate.
    func setOnFailure(_ f: @escaping () -> Void) { lock.withLock { onFailure = f } }

    /// Starts listening on 127.0.0.1 (ephemeral port) and returns the port.
    func start() async throws -> UInt16 {
        let params = NWParameters.tcp
        params.requiredInterfaceType = .loopback
        params.acceptLocalOnly = true
        params.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let l = try NWListener(using: params)
        l.newConnectionHandler = { [weak self] c in self?.accept(c) }
        lock.withLock { listener = l }
        let result = await withCheckedContinuation { (cont: CheckedContinuation<Result<UInt16, Error>, Never>) in
            let once = ResumeOnce(cont)
            l.stateUpdateHandler = { [weak self] state in
                switch state {
                case .ready:
                    if let p = l.port?.rawValue {
                        self?.lock.withLock { self?.alive = true }
                        once.resume(.success(p))
                    } else {
                        once.resume(.failure(HubError.transport("relay has no port")))
                    }
                case .failed(let e):
                    if !once.resume(.failure(e)) { self?.listenerDown() }
                case .cancelled:
                    if !once.resume(.failure(HubError.transport("relay cancelled"))) { self?.listenerDown() }
                default: break
                }
            }
            l.start(queue: queue)
        }
        if case .failure = result { l.cancel() }
        return try result.get()
    }

    /// The listener died after it was ready: mark dead, close sessions, tell the owner (unless we stopped it).
    private func listenerDown() {
        let (notify, all) = lock.withLock { () -> ((() -> Void)?, [RelaySession]) in
            let wasAlive = alive
            alive = false
            let all = Array(sessions.values); sessions.removeAll()
            let f = (wasAlive && !stopped) ? onFailure : nil
            onFailure = nil
            return (f, all)
        }
        all.forEach { $0.close() }
        notify?()
    }

    func stop() {
        let (l, all) = lock.withLock { () -> (NWListener?, [RelaySession]) in
            stopped = true
            alive = false
            onFailure = nil
            let all = Array(sessions.values); sessions.removeAll()
            let l = listener; listener = nil
            return (l, all)
        }
        l?.cancel()
        all.forEach { $0.close() }
    }

    /// Test hook: the listener fails as if the system had torn it down (not through `stop()`).
    func simulateListenerFailure() {
        let l = lock.withLock { listener }
        l?.cancel()
    }

    private func accept(_ inbound: NWConnection) {
        // Defence in depth: the listener is bound to 127.0.0.1, but refuse anything that is not loopback anyway.
        guard case .hostPort(let host, _) = inbound.endpoint, Self.isLoopback(host) else { inbound.cancel(); return }
        let session = RelaySession(inbound: inbound, queue: queue, idleTimeout: idleTimeout,
                                   makeUpstream: { [weak self] in self?.makeUpstream() }) { [weak self] s in
            guard let self else { return }
            _ = self.lock.withLock { self.sessions.removeValue(forKey: ObjectIdentifier(s)) }
        }
        let accepted = lock.withLock { () -> Bool in
            if stopped || sessions.count >= maxSessions { return false }
            sessions[ObjectIdentifier(session)] = session; return true
        }
        guard accepted else { inbound.cancel(); return }
        session.start()
    }

    private func makeUpstream() -> NWConnection {
        let tcp = NWProtocolTCP.Options()
        tcp.connectionTimeout = 5
        tcp.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcp)
        if let interface { params.requiredInterface = interface }
        params.prohibitedInterfaceTypes = [.other]   // never a tunnel (utun) interface
        return NWConnection(host: upstreamHost, port: upstreamPort, using: params)
    }

    static func isLoopback(_ host: NWEndpoint.Host) -> Bool {
        switch host {
        case .ipv4(let a): return a == .loopback
        case .ipv6(let a): return a == .loopback
        default: return false   // names (even "localhost") are refused: peers are always IP literals
        }
    }
}

/// One relayed connection: two pumps with back-pressure (the next read starts only once the write completed).
/// The upstream connection is created lazily, when the first inbound bytes arrive.
final class RelaySession: @unchecked Sendable {
    private let inbound: NWConnection
    private var upstream: NWConnection?
    private let queue: DispatchQueue
    private let idleTimeout: TimeInterval
    private let makeUpstream: () -> NWConnection?
    private let onClose: (RelaySession) -> Void
    private let lock = NSLock()
    private var closed = false
    private var finishedDirections = 0
    private var lastActivity = DispatchTime.now()

    init(inbound: NWConnection, queue: DispatchQueue, idleTimeout: TimeInterval,
         makeUpstream: @escaping () -> NWConnection?, onClose: @escaping (RelaySession) -> Void) {
        self.inbound = inbound; self.queue = queue; self.idleTimeout = idleTimeout
        self.makeUpstream = makeUpstream; self.onClose = onClose
    }

    func start() {
        inbound.stateUpdateHandler = { [weak self] state in
            switch state {
            case .failed, .cancelled: self?.close()
            default: break
            }
        }
        inbound.start(queue: queue)
        scheduleIdleCheck()
        // Wait for the client's first bytes (the TLS ClientHello) before dialling the hub.
        inbound.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, _ in
            guard let self else { return }
            guard let data, !data.isEmpty else { self.close(); return }
            self.touch()
            self.openUpstream(first: data, inboundComplete: isComplete)
        }
    }

    private func openUpstream(first: Data, inboundComplete: Bool) {
        guard let up = makeUpstream() else { close(); return }
        let proceed = lock.withLock { () -> Bool in
            if closed { return false }
            upstream = up; return true
        }
        guard proceed else { up.cancel(); return }
        up.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                up.send(content: first, completion: .contentProcessed { [weak self] err in
                    guard let self else { return }
                    if err != nil { self.close(); return }
                    self.touch()
                    if inboundComplete { self.finish(up) } else { self.pump(from: self.inbound, to: up) }
                })
                self.pump(from: up, to: self.inbound)
            case .failed, .cancelled: self.close()
            case .waiting: self.close()   // no route over the pinned interface: fail fast, the caller re-probes
            default: break
            }
        }
        up.start(queue: queue)
    }

    private func touch() { lock.withLock { lastActivity = .now() } }

    private func scheduleIdleCheck() {
        let interval = max(0.05, idleTimeout / 3)
        queue.asyncAfter(deadline: .now() + interval) { [weak self] in
            guard let self else { return }
            let (isClosed, idleFor) = self.lock.withLock {
                (self.closed, Double(DispatchTime.now().uptimeNanoseconds - self.lastActivity.uptimeNanoseconds) / 1e9)
            }
            if isClosed { return }
            if idleFor >= self.idleTimeout { self.close() } else { self.scheduleIdleCheck() }
        }
    }

    private func pump(from a: NWConnection, to b: NWConnection) {
        a.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                self.touch()
                b.send(content: data, completion: .contentProcessed { [weak self] sendError in
                    guard let self else { return }
                    if sendError != nil { self.close(); return }
                    if isComplete { self.finish(b) } else { self.pump(from: a, to: b) }
                })
            } else if isComplete {
                self.finish(b)
            } else if error != nil {
                self.close()
            } else {
                self.pump(from: a, to: b)
            }
        }
    }

    /// Half-close: forward EOF; when both directions are done, close.
    private func finish(_ b: NWConnection) {
        b.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .idempotent)
        let done = lock.withLock { () -> Bool in finishedDirections += 1; return finishedDirections >= 2 }
        if done { close() }
    }

    func close() {
        let (first, up) = lock.withLock { () -> (Bool, NWConnection?) in
            if closed { return (false, nil) }
            closed = true; return (true, upstream)
        }
        guard first else { return }
        inbound.cancel()
        up?.cancel()
        onClose(self)
    }
}
