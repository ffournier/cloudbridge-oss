// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import CryptoKit

// Read-only Apple modules (docs/modules/APPLE_MODULES.md): Calendar + Reminders (EventKit) and Contacts
// (Contacts.framework). Documented APIs only; no Apple credentials; never real user data in tests.
//
// `AppleModuleProvider` is the store-side protocol (`id`, `capability()`, `snapshot()`). The platform `ModuleProvider`
// (docs/MODULES.md) sees each module through `AppleModuleAdapter`, which `ModuleHost` routes like any other module.

/// macOS privacy (TCC) authorization of one module's store, independent of the framework's own enum.
public enum ModuleAuthorization: String, Sendable, Equatable {
    case authorized, notDetermined, denied, restricted, writeOnly
}

/// Per-module capability reported in the heartbeat (docs/MODULES.md §3).
public struct AppleModuleState: Codable, Equatable, Sendable {
    public var available: Bool
    public var authorized: Bool
    public var reason: String?
    public var version: String = "1"

    public init(available: Bool, authorized: Bool, reason: String?) {
        self.available = available; self.authorized = authorized; self.reason = reason
    }
}

/// A module's data, ready to be chunked: envelope fields (e.g. the calendar window) plus ordered collections. The
/// collections are sent in order, so parents (calendars, lists, groups) precede their children.
public struct ModuleSnapshot: Sendable {
    public var envelope: [String: String]
    public var collections: [(key: String, items: [any Encodable & Sendable])]

    public init(envelope: [String: String] = [:], collections: [(key: String, items: [any Encodable & Sendable])]) {
        self.envelope = envelope; self.collections = collections
    }

    public var itemCount: Int { collections.reduce(0) { $0 + $1.items.count } }
}

public protocol AppleModuleProvider: Sendable {
    /// Module id on the hub (`calendar`, `reminders`, `contacts`).
    var id: String { get }
    /// Info.plist key macOS requires before the permission can be requested.
    var usageDescriptionKey: String { get }
    /// NotificationCenter name the store posts when its data changes (EKEventStoreChanged, CNContactStoreDidChange).
    var changeNotification: Notification.Name? { get }
    func authorization() -> ModuleAuthorization
    /// Shows the macOS permission prompt (only ever called after the owner opted in on this Mac).
    func requestAccess() async -> Bool
    /// Reads the store. Apple identifiers never leave this call: everything returned is opaque or content.
    func snapshot(settings: AppleModuleSettings.State, now: Date) async throws -> ModuleSnapshot
}

extension AppleModuleProvider {
    /// Capability for the heartbeat, given the local opt-in and the Info.plist check (no prompt, no store access).
    public func capability(optedIn: Bool, hasUsageDescription: Bool) -> AppleModuleState {
        guard optedIn else { return AppleModuleState(available: false, authorized: false, reason: "not_enabled_on_mac") }
        guard hasUsageDescription else {
            return AppleModuleState(available: false, authorized: false, reason: "usage_description_missing")
        }
        switch authorization() {
        case .authorized: return AppleModuleState(available: true, authorized: true, reason: nil)
        case .notDetermined: return AppleModuleState(available: false, authorized: false, reason: "permission_not_requested")
        case .writeOnly: return AppleModuleState(available: false, authorized: false, reason: "permission_write_only")
        case .restricted: return AppleModuleState(available: false, authorized: false, reason: "permission_restricted")
        case .denied: return AppleModuleState(available: false, authorized: false, reason: "permission_denied")
        }
    }
}

/// Opaque ids: `hex(SHA-256("<module>:<kind>:" + identifier))[0..<32]`. Never the Apple identifier itself, and never
/// shaped like a photo asset id (26 chars base32).
public enum OpaqueID {
    public static func make(_ module: String, _ kind: String, _ identifier: String) -> String {
        let digest = SHA256.hash(data: Data("\(module):\(kind):\(identifier)".utf8))
        return digest.map { String(format: "%02x", $0) }.joined().prefix(32).lowercased()
    }
}

/// Field caps from docs/modules/APPLE_MODULES.md §5 (characters). The connector truncates; the hub refuses longer.
public enum TextCap {
    public static func cap(_ s: String?, _ max: Int) -> String? {
        guard let s else { return nil }
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines)
        if t.isEmpty { return nil }
        return t.count <= max ? t : String(t.prefix(max))
    }

    public static func required(_ s: String?, _ max: Int, fallback: String) -> String {
        cap(s, max) ?? fallback
    }
}

/// RFC 3339 formatting for the wire: UTC seconds, and floating dates for all-day items.
public enum WireDate {
    public static func utc(_ d: Date) -> String { ISO.string(d) }

    /// `YYYY-MM-DDT00:00:00Z` for the calendar day `d` falls on in `calendar` (all-day: only the date is meaningful).
    public static func floating(_ d: Date, calendar: Calendar) -> String {
        let c = calendar.dateComponents([.year, .month, .day], from: d)
        return floating(year: c.year ?? 1970, month: c.month ?? 1, day: c.day ?? 1)
    }

    public static func floating(year: Int, month: Int, day: Int) -> String {
        String(format: "%04d-%02d-%02dT00:00:00Z", year, month, day)
    }

    /// `#RRGGBB` from 0…1 RGB components.
    public static func hexColor(red: Double, green: Double, blue: Double) -> String {
        func b(_ v: Double) -> Int { Int((min(max(v, 0), 1) * 255).rounded()) }
        return String(format: "#%02X%02X%02X", b(red), b(green), b(blue))
    }
}

/// The owner's local opt-in per module, changed only by `cloudbridge-connector module …` on this Mac. The hub cannot
/// change it. Bound to the pairing (client id + CA hash) like the Private-gallery switch: re-pairing voids it.
public struct AppleModuleSettings: Sendable {
    public struct CalendarOptions: Codable, Equatable, Sendable {
        public var includeNotes = false
        public var excludedCalendars: [String] = []
        public init(includeNotes: Bool = false, excludedCalendars: [String] = []) {
            self.includeNotes = includeNotes; self.excludedCalendars = excludedCalendars
        }
    }

    public struct State: Codable, Equatable, Sendable {
        public var enabled: [String] = []
        public var calendar = CalendarOptions()
        public var clientID: String?
        public var caSHA256: String?
        public init(enabled: [String] = [], calendar: CalendarOptions = CalendarOptions(), clientID: String? = nil,
                    caSHA256: String? = nil) {
            self.enabled = enabled; self.calendar = calendar; self.clientID = clientID; self.caSHA256 = caSHA256
        }
        public func isEnabled(_ id: String) -> Bool { enabled.contains(id) }
    }

    public static let moduleIDs = ["calendar", "contacts", "reminders"]

    let url: URL
    let pairing: @Sendable () -> ConnectorConfig?

    public init(url: URL, pairing: @escaping @Sendable () -> ConnectorConfig?) {
        self.url = url; self.pairing = pairing
    }

    public static var standard: AppleModuleSettings {
        AppleModuleSettings(url: ConnectorStore.directory.appendingPathComponent("modules.json"),
                            pairing: { ConnectorStore.loadConfig() })
    }

    /// The current state; everything off unless the file exists and belongs to the current pairing.
    public func load() -> State {
        guard let d = try? Data(contentsOf: url), let s = try? JSONDecoder().decode(State.self, from: d),
              let cfg = pairing(), s.clientID == cfg.clientID, s.caSHA256 == cfg.caSHA256 else { return State() }
        return s
    }

    public func update(_ change: (inout State) -> Void) throws {
        guard let cfg = pairing() else {
            throw HubError.http(412, "not paired: pair the connector before enabling a module")
        }
        var s = load()
        change(&s)
        s.enabled = Self.moduleIDs.filter { s.enabled.contains($0) }
        s.clientID = cfg.clientID
        s.caSHA256 = cfg.caSHA256
        let enc = JSONEncoder()
        enc.outputFormatting = [.prettyPrinted, .sortedKeys]
        try Self.writePrivate(enc.encode(s), to: url)
    }

    /// 0700 parent directory, 0600 file, atomic, never through a symlink (same rules as `ConnectorStore.writePrivate`,
    /// but for an arbitrary location so tests use a temporary directory).
    static func writePrivate(_ data: Data, to url: URL) throws {
        let fm = FileManager.default
        let dir = url.deletingLastPathComponent()
        try fm.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        if let type = try? fm.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType, type == .typeSymbolicLink {
            throw CocoaError(.fileWriteNoPermission)
        }
        try data.write(to: url, options: .atomic)
        try fm.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }

    public func setEnabled(_ id: String, _ on: Bool) throws {
        guard Self.moduleIDs.contains(id) else { throw HubError.http(400, "unknown module \(id)") }
        try update { s in
            if on { if !s.enabled.contains(id) { s.enabled.append(id) } } else { s.enabled.removeAll { $0 == id } }
        }
    }

    public func remove() { try? FileManager.default.removeItem(at: url) }
}

/// What the sync engine needs from the hub (implemented over `HubClient`; faked in tests).
public protocol ModuleTransport: Sendable {
    func postSync(module: String, chunk: SyncChunk) async throws
    func clear(module: String) async throws
}

public enum ModuleTransportError: Error, Equatable {
    case outOfOrder, disabledOnHub
}
