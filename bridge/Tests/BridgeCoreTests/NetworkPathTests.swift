// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
import Network
@testable import BridgeCore

/// Pure path-selection logic (docs/NETWORKING.md). The same vectors are in the Android PathPolicyTest.
final class NetworkPathTests: XCTestCase {
    private func state(_ route: RouteKind, failures: Int = 0, lastSwitch: Int64 = 0, reachable: Bool? = true) -> PathDecisionState {
        var s = PathDecisionState()
        s.route = route; s.directFailures = failures; s.lastSwitchAtMs = lastSwitch; s.fallbackReachable = reachable
        return s
    }

    func testStartPicksDirectWhenItWorks() {
        let n = PathPolicy.decide(PathDecisionState(), trigger: .start, direct: .ok, fallback: nil, nowMs: 1_000)
        XCTAssertEqual(n.route, .direct)
        XCTAssertEqual(PathStatus.of(n, directLabel: "Wi-Fi en0", defaultIsVPN: true).label, "Direct (Wi-Fi en0)")
        XCTAssertNil(PathPolicy.nextProbeDelayMs(n, nowMs: 1_000), "direct and healthy: event-driven only")
    }

    func testStartFallsBackToVpnWhenDirectFails() {
        let s = PathDecisionState()
        XCTAssertTrue(PathPolicy.needsFallbackProbe(s, direct: .failed, trigger: .start))
        let n = PathPolicy.decide(s, trigger: .start, direct: .failed, fallback: .ok, nowMs: 1_000)
        XCTAssertEqual(n.route, .fallback)
        XCTAssertEqual(PathStatus.of(n, directLabel: "Wi-Fi en0", defaultIsVPN: true), .vpn(directBlocked: false))
        XCTAssertEqual(PathStatus.of(n, directLabel: nil, defaultIsVPN: true).label, "Twingate")
        XCTAssertEqual(PathPolicy.nextProbeDelayMs(n, nowMs: 1_000), PathPolicy.fallbackRecheckMs)
    }

    func testNothingWorksIsUnreachableAndRechecksSooner() {
        let n = PathPolicy.decide(PathDecisionState(), trigger: .start, direct: .notAvailable, fallback: .failed, nowMs: 0)
        XCTAssertEqual(PathStatus.of(n, directLabel: nil, defaultIsVPN: true), .unreachable)
        XCTAssertEqual(PathPolicy.nextProbeDelayMs(n, nowMs: 0), PathPolicy.unreachableRecheckMs)
    }

    func testOneRequestFailureDoesNotLeaveDirect() {
        let s = state(.direct, lastSwitch: 0)
        XCTAssertFalse(PathPolicy.needsFallbackProbe(s, direct: .failed, trigger: .requestFailure))
        let n = PathPolicy.decide(s, trigger: .requestFailure, direct: .failed, fallback: nil, nowMs: 100_000)
        XCTAssertEqual(n.route, .direct)
        XCTAssertEqual(n.directFailures, 1)
        XCTAssertEqual(PathPolicy.nextProbeDelayMs(n, nowMs: 100_000), PathPolicy.confirmDirectFailureMs)
        // Second consecutive failure (the confirm probe) leaves direct.
        XCTAssertTrue(PathPolicy.needsFallbackProbe(n, direct: .failed, trigger: .periodic))
        let m = PathPolicy.decide(n, trigger: .periodic, direct: .failed, fallback: .ok, nowMs: 103_000)
        XCTAssertEqual(m.route, .fallback)
        XCTAssertEqual(m.lastSwitchAtMs, 103_000)
    }

    func testTransientFailureThenSuccessStaysDirect() {
        let n = PathPolicy.decide(state(.direct), trigger: .requestFailure, direct: .failed, fallback: nil, nowMs: 100_000)
        let m = PathPolicy.decide(n, trigger: .periodic, direct: .ok, fallback: nil, nowMs: 103_000)
        XCTAssertEqual(m.route, .direct)
        XCTAssertEqual(m.directFailures, 0)
        XCTAssertNil(PathPolicy.nextProbeDelayMs(m, nowMs: 103_000))
    }

    func testNetworkChangeLeavesDirectImmediately() {
        let n = PathPolicy.decide(state(.direct), trigger: .networkChange, direct: .failed, fallback: .ok, nowMs: 5_000)
        XCTAssertEqual(n.route, .fallback)
    }

    func testLosingThePhysicalNetworkLeavesDirectImmediately() {
        let n = PathPolicy.decide(state(.direct), trigger: .requestFailure, direct: .notAvailable, fallback: .ok, nowMs: 5_000)
        XCTAssertEqual(n.route, .fallback)
    }

    func testBindDeniedLeavesDirectAndIsShown() {
        let n = PathPolicy.decide(state(.direct), trigger: .periodic, direct: .bindDenied, fallback: .ok, nowMs: 5_000)
        XCTAssertEqual(n.route, .fallback)
        XCTAssertTrue(n.directBlocked)
        XCTAssertEqual(PathStatus.of(n, directLabel: nil, defaultIsVPN: true).label, "Twingate (direct path blocked by the VPN)")
    }

    func testPeriodicReturnToDirectRespectsDwell() {
        // Switched to the fallback at t=100 s; direct works again at t=130 s (inside the 60 s dwell).
        let s = state(.fallback, failures: 2, lastSwitch: 100_000)
        let n = PathPolicy.decide(s, trigger: .periodic, direct: .ok, fallback: nil, nowMs: 130_000)
        XCTAssertEqual(n.route, .fallback)
        XCTAssertTrue(n.returnPending)
        XCTAssertEqual(PathPolicy.nextProbeDelayMs(n, nowMs: 130_000), 30_000, "re-probe when the dwell ends")
        let m = PathPolicy.decide(n, trigger: .periodic, direct: .ok, fallback: nil, nowMs: 160_000)
        XCTAssertEqual(m.route, .direct)
        XCTAssertFalse(m.returnPending)
    }

    func testNetworkChangeReturnsToDirectWithoutWaiting() {
        let s = state(.fallback, failures: 2, lastSwitch: 100_000)
        let n = PathPolicy.decide(s, trigger: .networkChange, direct: .ok, fallback: nil, nowMs: 101_000)
        XCTAssertEqual(n.route, .direct)
    }

    func testFallbackStaysWhileDirectStillFails() {
        let s = state(.fallback, failures: 2, lastSwitch: 0)
        let n = PathPolicy.decide(s, trigger: .periodic, direct: .failed, fallback: .ok, nowMs: 400_000)
        XCTAssertEqual(n.route, .fallback)
        XCTAssertEqual(n.directFailures, 3)
        XCTAssertEqual(n.lastSwitchAtMs, 0)
    }

    func testDefaultRouteLabelWithoutVpn() {
        let n = PathPolicy.decide(PathDecisionState(), trigger: .start, direct: .notAvailable, fallback: .ok, nowMs: 0)
        XCTAssertEqual(PathStatus.of(n, directLabel: nil, defaultIsVPN: false), .defaultRoute)
        XCTAssertEqual(PathStatus.of(PathDecisionState(), directLabel: nil, defaultIsVPN: true), .checking)
    }

    func testTransportFailureClassification() {
        XCTAssertTrue(HubRouter.isTransportFailure(URLError(.timedOut)))
        XCTAssertTrue(HubRouter.isTransportFailure(URLError(.cannotConnectToHost)))
        XCTAssertTrue(HubRouter.isTransportFailure(URLError(.networkConnectionLost)))
        XCTAssertFalse(HubRouter.isTransportFailure(URLError(.cancelled)))
        XCTAssertFalse(HubRouter.isTransportFailure(HubError.http(500, "x")))
    }

    func testStrongerTriggerWins() {
        XCTAssertEqual(HubRouter.stronger(nil, .periodic), .periodic)
        XCTAssertEqual(HubRouter.stronger(.periodic, .networkChange), .networkChange)
        XCTAssertEqual(HubRouter.stronger(.start, .requestFailure), .start)
    }

    func testRelayAcceptsOnlyLoopback() {
        XCTAssertTrue(DirectRelay.isLoopback(.ipv4(.loopback)))
        XCTAssertTrue(DirectRelay.isLoopback(.ipv6(.loopback)))
        XCTAssertFalse(DirectRelay.isLoopback(.ipv4(IPv4Address("10.0.0.10")!)))
        XCTAssertFalse(DirectRelay.isLoopback(.name("localhost", nil)), "names are refused (review L1)")
    }

    // MARK: Relay resource limits and liveness (security review M1, M2)

    private func waitUntil(_ timeout: TimeInterval, _ cond: () -> Bool) async -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end { if cond() { return true }; try? await Task.sleep(nanoseconds: 20_000_000) }
        return cond()
    }

    /// Opens a client to the relay that sends nothing; returns it and a flag set when the relay closes it.
    private func silentClient(port: UInt16, queue: DispatchQueue) -> (NWConnection, () -> Bool) {
        let c = NWConnection(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!, using: .tcp)
        let lock = NSLock(); var closed = false
        c.stateUpdateHandler = { s in
            if case .ready = s {
                c.receive(minimumIncompleteLength: 1, maximumLength: 1024) { _, _, done, err in
                    if done || err != nil { lock.withLock { closed = true } }
                }
            }
            if case .failed = s { lock.withLock { closed = true } }
        }
        c.start(queue: queue)
        return (c, { lock.withLock { closed } })
    }

    func testRelayRefusesConnectionsBeyondTheCap() async throws {
        // Upstream is a port nobody listens on: the relay must not dial it before the client sends bytes anyway.
        let relay = DirectRelay(host: "127.0.0.1", port: 9, interface: nil, maxSessions: 2, idleTimeout: 30)
        let port = try await relay.start()
        defer { relay.stop() }
        let q = DispatchQueue(label: "test.cap")
        let (a, aClosed) = silentClient(port: port, queue: q)
        let (b, bClosed) = silentClient(port: port, queue: q)
        let reachedTwo = await waitUntil(3) { relay.sessionCount == 2 }
        XCTAssertTrue(reachedTwo)
        let (c, cClosed) = silentClient(port: port, queue: q)
        let refused = await waitUntil(3) { cClosed() }
        XCTAssertTrue(refused, "the third connection is refused")
        XCTAssertFalse(aClosed()); XCTAssertFalse(bClosed())
        XCTAssertEqual(relay.sessionCount, 2)
        [a, b, c].forEach { $0.cancel() }
    }

    func testRelayClosesIdleConnections() async throws {
        let relay = DirectRelay(host: "127.0.0.1", port: 9, interface: nil, maxSessions: 4, idleTimeout: 0.3)
        let port = try await relay.start()
        defer { relay.stop() }
        let q = DispatchQueue(label: "test.idle")
        let (c, closed) = silentClient(port: port, queue: q)
        let accepted = await waitUntil(3) { relay.sessionCount == 1 }
        XCTAssertTrue(accepted)
        let idleClosed = await waitUntil(3) { closed() && relay.sessionCount == 0 }
        XCTAssertTrue(idleClosed, "a client that never sends is closed after the idle timeout")
        c.cancel()
    }

    func testRelayListenerFailureIsReportedAndItsPortIsNotReused() async throws {
        let relay = DirectRelay(host: "127.0.0.1", port: 9, interface: nil)
        let lock = NSLock(); var failures = 0
        relay.setOnFailure { lock.withLock { failures += 1 } }
        let port = try await relay.start()
        XCTAssertTrue(relay.isAlive)
        XCTAssertEqual(HubRouter.reusablePort(relay: relay, port: port, relayInterface: "en0", wanted: "en0"), port)
        XCTAssertNil(HubRouter.reusablePort(relay: relay, port: port, relayInterface: "en0", wanted: "en7"))
        relay.simulateListenerFailure()
        let reported = await waitUntil(3) { lock.withLock { failures } == 1 }
        XCTAssertTrue(reported)
        XCTAssertFalse(relay.isAlive)
        XCTAssertNil(HubRouter.reusablePort(relay: relay, port: port, relayInterface: "en0", wanted: "en0"),
                     "a dead relay's cached port is never handed out")
        relay.stop()
    }

    func testStoppingTheRelayIsNotReportedAsAFailure() async throws {
        let relay = DirectRelay(host: "127.0.0.1", port: 9, interface: nil)
        let lock = NSLock(); var failures = 0
        relay.setOnFailure { lock.withLock { failures += 1 } }
        _ = try await relay.start()
        relay.stop()
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(lock.withLock { failures }, 0)
        XCTAssertFalse(relay.isAlive)
    }

    func testInitialSelectionWaitCoversTheWorstCaseEvaluation() {
        let worst = Double(1_000 + 1_000 + PathPolicy.probeTimeoutMs * 2 + PathPolicy.fallbackProbeTimeoutMs) / 1000
        XCTAssertGreaterThanOrEqual(HubRouter.initialSelectionWorstCaseSeconds, worst)
    }

    /// The relay copies bytes both ways (and propagates EOF). Upstream is a local echo listener; no interface pinning.
    func testRelayForwardsBytesBothWays() async throws {
        let echo = try NWListener(using: .tcp, on: .any)
        let q = DispatchQueue(label: "test.echo")
        echo.newConnectionHandler = { c in
            c.start(queue: q)
            func loop() {
                c.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, done, _ in
                    if let data, !data.isEmpty { c.send(content: data, completion: .contentProcessed { _ in loop() }) }
                    else if done { c.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .idempotent) }
                }
            }
            loop()
        }
        let echoPort: UInt16 = try await withCheckedContinuation { (cont: CheckedContinuation<Result<UInt16, Error>, Never>) in
            let once = ResumeOnce(cont)
            echo.stateUpdateHandler = { s in
                if case .ready = s { once.resume(.success(echo.port!.rawValue)) }
                if case .failed(let e) = s { once.resume(.failure(e)) }
            }
            echo.start(queue: q)
        }.get()
        defer { echo.cancel() }

        let relay = DirectRelay(host: "127.0.0.1", port: echoPort, interface: nil)
        let relayPort = try await relay.start()
        defer { relay.stop() }

        let client = NWConnection(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: relayPort)!, using: .tcp)
        let payload = Data((0..<200_000).map { UInt8($0 % 251) })
        let received: Data = try await withCheckedThrowingContinuation { cont in
            var buffer = Data()
            var finished = false
            func finish(_ r: Result<Data, Error>) { if !finished { finished = true; cont.resume(with: r) } }
            func read() {
                client.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, done, err in
                    if let data { buffer.append(data) }
                    if buffer.count >= payload.count || done { finish(.success(buffer)); return }
                    if let err { finish(.failure(err)); return }
                    read()
                }
            }
            client.stateUpdateHandler = { s in
                if case .ready = s {
                    client.send(content: payload, completion: .contentProcessed { _ in })
                    read()
                }
                if case .failed(let e) = s { finish(.failure(e)) }
            }
            client.start(queue: q)
            q.asyncAfter(deadline: .now() + 10) { finish(.failure(URLError(.timedOut))) }
        }
        client.cancel()
        XCTAssertEqual(received, payload)
    }
}
