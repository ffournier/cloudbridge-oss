// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

/// One chunk of the hub sync protocol (docs/modules/APPLE_MODULES.md §3), encoded with the hub's snake_case encoder.
public struct SyncChunk: Encodable, Sendable {
    public let syncID: String
    public let seq: Int
    public let final: Bool
    public let envelope: [String: String]
    public let collections: [(key: String, items: [any Encodable & Sendable])]

    struct Key: CodingKey {
        var stringValue: String
        var intValue: Int? { nil }
        init(_ s: String) { stringValue = s }
        init?(stringValue: String) { self.stringValue = stringValue }
        init?(intValue: Int) { nil }
    }

    struct Items: Encodable {
        let items: [any Encodable & Sendable]
        func encode(to encoder: Encoder) throws {
            var c = encoder.unkeyedContainer()
            for i in items { try c.encode(AnyEncodable(i)) }
        }
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: Key.self)
        try c.encode(syncID, forKey: Key("sync_id"))
        try c.encode(seq, forKey: Key("seq"))
        try c.encode(final, forKey: Key("final"))
        for (k, v) in envelope.sorted(by: { $0.key < $1.key }) { try c.encode(v, forKey: Key(k)) }
        for col in collections { try c.encode(Items(items: col.items), forKey: Key(col.key)) }
    }

    /// Item count per collection key (for tests and logs: counts only, never content).
    public var counts: [String: Int] {
        Dictionary(collections.map { ($0.key, $0.items.count) }, uniquingKeysWith: +)
    }
}

/// Packs a snapshot into chunks that respect the hub limits: ≤ `maxItems` per collection per chunk and an encoded body
/// ≤ `maxBytes` (the hub's 64 KiB JSON limit for module routes, minus headroom). Always yields at least one chunk, so an
/// empty snapshot still finalises (and clears) the hub copy. An item that alone exceeds the budget is dropped and
/// counted (field caps make that impossible for well-formed data).
public enum SyncChunker {
    public static let defaultMaxBytes = 56 * 1024
    public static let defaultMaxItems = 500
    static let envelopeReserve = 512

    public static func chunks(_ snap: ModuleSnapshot, syncID: String, maxBytes: Int = defaultMaxBytes,
                              maxItems: Int = defaultMaxItems) throws -> (chunks: [SyncChunk], dropped: Int) {
        let enc = JSONEncoder.hub
        var pages: [[(key: String, items: [any Encodable & Sendable])]] = []
        var current: [(key: String, items: [any Encodable & Sendable])] = []
        var bytes = envelopeReserve + snap.envelope.reduce(0) { $0 + $1.key.utf8.count + $1.value.utf8.count + 8 }
        let base = bytes
        var dropped = 0

        func flush() {
            if !current.isEmpty { pages.append(current) }
            current = []
            bytes = base
        }

        for col in snap.collections {
            for item in col.items {
                let size = try enc.encode(AnyEncodable(item)).count + 1
                if base + size + col.key.utf8.count + 4 > maxBytes { dropped += 1; continue }
                let countInCol = current.last?.key == col.key ? current.last!.items.count : 0
                let keyCost = current.last?.key == col.key ? 0 : col.key.utf8.count + 6
                if bytes + size + keyCost > maxBytes || countInCol >= maxItems { flush() }
                if current.last?.key == col.key {
                    current[current.count - 1].items.append(item)
                } else {
                    current.append((key: col.key, items: [item]))
                    bytes += col.key.utf8.count + 6
                }
                bytes += size
            }
        }
        flush()
        if pages.isEmpty { pages = [[]] }
        let out = pages.enumerated().map { i, cols in
            SyncChunk(syncID: syncID, seq: i, final: i == pages.count - 1, envelope: snap.envelope, collections: cols)
        }
        return (out, dropped)
    }

    public static func newSyncID() -> String {
        (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }
}

/// Runs the Apple modules: keeps each module's heartbeat state, syncs enabled+authorized modules to the hub (on a
/// timer, on store-change notifications, and on `<id>.refresh` tasks), and clears the hub copy when the owner turns the
/// local opt-in off or macOS permission is missing. Logs carry module ids and counts only.
public actor AppleModuleSync {
    public static let syncInterval: TimeInterval = 600
    public static let changeDebounce: TimeInterval = 5
    public static let disabledOnHubBackoff: TimeInterval = 1800

    let providers: [String: any AppleModuleProvider]
    let order: [String]
    let settings: AppleModuleSettings
    let transport: any ModuleTransport
    let hasUsageDescription: @Sendable (String) -> Bool
    let log: @Sendable (String) -> Void
    let clock: @Sendable () -> Date

    private(set) var states: [String: AppleModuleState] = [:]
    private var lastSync: [String: Date] = [:]
    private var dirtySince: [String: Date] = [:]
    private var hubDisabledUntil: [String: Date] = [:]
    /// Modules whose hub copy is known to be clear while they are off (avoids a clear call on every tick).
    private var clearedWhileOff: Set<String> = []
    private var observers: [NSObjectProtocol] = []

    public init(providers: [any AppleModuleProvider], settings: AppleModuleSettings, transport: any ModuleTransport,
                hasUsageDescription: @escaping @Sendable (String) -> Bool = { Bundle.main.object(forInfoDictionaryKey: $0) != nil },
                log: @escaping @Sendable (String) -> Void, clock: @escaping @Sendable () -> Date = { Date() }) {
        var map: [String: any AppleModuleProvider] = [:]
        for p in providers { map[p.id] = p }
        self.providers = map
        self.order = providers.map(\.id)
        self.settings = settings
        self.transport = transport
        self.hasUsageDescription = hasUsageDescription
        self.log = log
        self.clock = clock
    }

    /// Heartbeat `modules` map. Modules not yet evaluated report "not enabled" (never "available" by default).
    public func heartbeatStates() -> [String: AppleModuleState] {
        var out: [String: AppleModuleState] = [:]
        for id in order {
            out[id] = states[id] ?? AppleModuleState(available: false, authorized: false, reason: "not_enabled_on_mac")
        }
        return out
    }

    public enum TickResult: Equatable, Sendable {
        case synced(Int), skipped(String), failed(String)
    }

    /// Marks a module dirty (store changed); it syncs after `changeDebounce`.
    public func markDirty(_ module: String) {
        if dirtySince[module] == nil { dirtySince[module] = clock() }
    }

    /// One evaluation of one module: state, clear-when-off, permission request, sync when due.
    @discardableResult
    public func tick(module id: String, force: Bool = false) async -> TickResult {
        guard let p = providers[id] else { return .skipped("unknown_module") }
        let st = settings.load()
        let optedIn = st.isEnabled(id)
        let plist = hasUsageDescription(p.usageDescriptionKey)
        if optedIn && plist && p.authorization() == .notDetermined {
            // The owner opted in on this Mac: now (and only now) macOS may ask for the permission.
            let granted = await p.requestAccess()
            log("module \(id): permission \(granted ? "granted" : "not granted")")
        }
        var state = p.capability(optedIn: optedIn, hasUsageDescription: plist)
        let now = clock()
        if let until = hubDisabledUntil[id], until > now, !force {
            state.available = false
            state.reason = "disabled_on_hub"
            states[id] = state
            return .skipped("disabled_on_hub")
        }
        states[id] = state
        guard state.available else {
            // Off on this Mac, or no permission: the hub must not keep a copy.
            if !clearedWhileOff.contains(id) {
                do {
                    try await transport.clear(module: id)
                    clearedWhileOff.insert(id)
                    lastSync[id] = nil
                    log("module \(id): hub copy cleared (\(state.reason ?? "off"))")
                } catch {
                    log("module \(id): clear failed: \(Connector.errorKey(error))")
                }
            }
            return .skipped(state.reason ?? "unavailable")
        }
        let due = force || lastSync[id].map { now.timeIntervalSince($0) >= Self.syncInterval } ?? true
            || dirtySince[id].map { now.timeIntervalSince($0) >= Self.changeDebounce } ?? false
        guard due else { return .skipped("not_due") }
        do {
            let n = try await syncOnce(p, settings: st, now: now)
            lastSync[id] = clock()
            dirtySince[id] = nil
            clearedWhileOff.remove(id)
            hubDisabledUntil[id] = nil
            return .synced(n)
        } catch ModuleTransportError.disabledOnHub {
            hubDisabledUntil[id] = now.addingTimeInterval(Self.disabledOnHubBackoff)
            states[id]?.available = false
            states[id]?.reason = "disabled_on_hub"
            log("module \(id): disabled on the hub; retrying in 30 min")
            return .skipped("disabled_on_hub")
        } catch {
            log("module \(id): sync failed: \(Connector.errorKey(error))")
            return .failed("sync_failed")
        }
    }

    /// Reads the store and sends the whole snapshot. A `sync_out_of_order` answer (e.g. a concurrent sync, or a hub
    /// restart mid-sync) restarts once from seq 0 with a new sync id.
    func syncOnce(_ p: any AppleModuleProvider, settings st: AppleModuleSettings.State, now: Date) async throws -> Int {
        let snap = try await p.snapshot(settings: st, now: now)
        for attempt in 0..<2 {
            let (chunks, dropped) = try SyncChunker.chunks(snap, syncID: SyncChunker.newSyncID())
            if dropped > 0 { log("module \(p.id): \(dropped) oversize item(s) skipped") }
            do {
                for c in chunks {
                    // Re-check the owner's switch between chunks: turning it off stops the upload immediately.
                    guard settings.load().isEnabled(p.id) else { throw ModuleSyncError.disabledMidSync }
                    try await transport.postSync(module: p.id, chunk: c)
                }
                log("module \(p.id): synced \(snap.itemCount) item(s) in \(chunks.count) chunk(s)")
                return snap.itemCount
            } catch ModuleTransportError.outOfOrder where attempt == 0 {
                continue
            }
        }
        throw ModuleTransportError.outOfOrder
    }

    /// Runs forever: evaluates every module every `tickSeconds`, and observes store-change notifications.
    public func run(tickSeconds: UInt64 = 5) async {
        startObserving()
        while !Task.isCancelled {
            for id in order { await tick(module: id) }
            try? await Task.sleep(nanoseconds: tickSeconds * 1_000_000_000)
        }
    }

    private func startObserving() {
        guard observers.isEmpty else { return }
        for (id, p) in providers {
            guard let name = p.changeNotification else { continue }
            let token = NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { [weak self] _ in
                guard let self else { return }
                Task { await self.markDirty(id) }
            }
            observers.append(token)
        }
    }
}

enum ModuleSyncError: Error { case disabledMidSync }

/// `ModuleTransport` over the pinned `HubClient`.
public struct HubModuleTransport: ModuleTransport {
    let hub: HubClient
    public init(hub: HubClient) { self.hub = hub }

    struct SyncReply: Decodable { let ok: Bool? }

    static func map(_ error: Error) -> Error {
        if case HubError.http(409, let body) = error {
            if body.contains("sync_out_of_order") { return ModuleTransportError.outOfOrder }
            if body.contains("module_disabled") { return ModuleTransportError.disabledOnHub }
        }
        // A hub without this module (older version): same as disabled there.
        if case HubError.http(404, _) = error { return ModuleTransportError.disabledOnHub }
        return error
    }

    public func postSync(module: String, chunk: SyncChunk) async throws {
        do { _ = try await hub.json(SyncReply.self, "api/v1/connector/m/\(module)/sync", method: "POST", body: chunk) }
        catch { throw Self.map(error) }
    }

    public func clear(module: String) async throws {
        do {
            _ = try await hub.json(SyncReply.self, "api/v1/connector/m/\(module)/clear", method: "POST", body: [String: String]())
        } catch HubError.http(404, _) {
            return   // the hub does not have this module, so it holds nothing to clear
        }
    }
}
