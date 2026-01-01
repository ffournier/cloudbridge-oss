// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Security

/// Connector configuration. The bearer token lives only in the macOS Keychain. The CA certificate is public and is
/// stored in Application Support with mode 0600.
public struct ConnectorConfig: Codable, Equatable {
    public var hubURL: URL
    public var caSHA256: String
    public var clientID: String
}

public enum ConnectorInstanceError: Error, CustomStringConvertible, Equatable {
    case invalidName, conflictsWithApp, alreadySelected
    public var description: String {
        switch self {
        case .invalidName: return "instance_name_invalid"
        case .conflictsWithApp: return "instance_conflicts_with_app_bundle"
        case .alreadySelected: return "instance_already_selected"
        }
    }
}

/// A connector instance: an independent pairing, state directory and Keychain item, so a second connector (for
/// example the beta hub's, `--instance beta`) runs next to the production one without sharing anything with it.
///
/// - The default instance (no name) keeps the historical locations: `~/Library/Application Support/CloudBridge/` and
///   Keychain account `hub-token`. Nothing about the production connector changes.
/// - A named instance lives in `~/Library/Application Support/CloudBridge/instances/<name>/` with Keychain account
///   `hub-token.<name>`: its own pairing, import ledger, journal, module switches, Private-gallery and write-back
///   switches (all off by default).
/// - The name comes from `--instance <name>`, else `CB_CONNECTOR_INSTANCE`, else the app bundle's `CBConnectorInstance`
///   Info.plist key. An app bundle that declares an instance only ever runs that instance.
public final class ConnectorInstance: @unchecked Sendable {
    public static let infoPlistKey = "CBConnectorInstance"
    public static let environmentKey = "CB_CONNECTOR_INSTANCE"
    static let shared = ConnectorInstance()
    private let lock = NSLock()
    private var selected: String?
    private var locked = false

    /// The selected instance name; nil = the default (production) instance.
    public static var name: String? { shared.lock.lock(); defer { shared.lock.unlock() }; return shared.selected }

    /// `[a-z][a-z0-9-]{0,15}`, and not `default` (which would be ambiguous with the unnamed instance).
    public static func isValid(_ name: String) -> Bool {
        // Character by character (a regex `$` would also accept a trailing newline).
        guard name != "default", (1...16).contains(name.unicodeScalars.count),
              let first = name.unicodeScalars.first, ("a"..."z").contains(first) else { return false }
        return name.unicodeScalars.allSatisfy { ("a"..."z").contains($0) || ("0"..."9").contains($0) || $0 == "-" }
    }

    /// Which instance to run, from the command-line flag, the environment and the app bundle's declaration.
    public static func resolve(flag: String?, environment: String?, bundle: String?) throws -> String? {
        for v in [flag, environment, bundle].compactMap({ $0 }) where !isValid(v) { throw ConnectorInstanceError.invalidName }
        let requested = flag ?? environment
        if let b = bundle {
            if let r = requested, r != b { throw ConnectorInstanceError.conflictsWithApp }
            return b
        }
        return requested
    }

    /// Selects the instance once, at process start, before any state is read. Later calls fail.
    public static func select(_ name: String?) throws {
        if let n = name, !isValid(n) { throw ConnectorInstanceError.invalidName }
        shared.lock.lock(); defer { shared.lock.unlock() }
        guard !shared.locked else { throw ConnectorInstanceError.alreadySelected }
        shared.selected = name
        shared.locked = true
    }

    /// Removes `--instance <name>` / `--instance=<name>` from `args` and returns the name (nil when absent).
    public static func extractFlag(_ args: inout [String]) throws -> String? {
        var out: String?
        var i = 0
        while i < args.count {
            let a = args[i]
            if a == "--instance" {
                guard i + 1 < args.count else { throw ConnectorInstanceError.invalidName }
                out = args[i + 1]; args.removeSubrange(i...(i + 1)); continue
            }
            if a.hasPrefix("--instance=") { out = String(a.dropFirst("--instance=".count)); args.remove(at: i); continue }
            i += 1
        }
        return out
    }

    static func directory(base: URL, name: String?) -> URL {
        guard let n = name else { return base }
        return base.appendingPathComponent("instances", isDirectory: true).appendingPathComponent(n, isDirectory: true)
    }

    static func keychainAccount(name: String?) -> String { name.map { "hub-token.\($0)" } ?? "hub-token" }
}

public enum ConnectorStore {
    static let service = "app.cloudbridge.connector"
    static var account: String { ConnectorInstance.keychainAccount(name: ConnectorInstance.name) }

    static var baseDirectory: URL {
        FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/CloudBridge")
    }

    /// This instance's private state directory (see `ConnectorInstance`).
    public static var directory: URL { ConnectorInstance.directory(base: baseDirectory, name: ConnectorInstance.name) }
    static var configURL: URL { directory.appendingPathComponent("connector.json") }
    static var caURL: URL { directory.appendingPathComponent("hub-ca.der") }

    public static func ensureDirectory() throws {
        let fm = FileManager.default
        try fm.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory.path)
        if ConnectorInstance.name != nil {
            // A named instance also keeps the parent directories private (`CloudBridge/` and `CloudBridge/instances/`).
            for d in [baseDirectory, baseDirectory.appendingPathComponent("instances", isDirectory: true)] {
                try fm.setAttributes([.posixPermissions: 0o700], ofItemAtPath: d.path)
            }
        }
    }

    public static func writePrivate(_ data: Data, to url: URL) throws {
        try ensureDirectory()
        if let type = try? FileManager.default.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType,
           type == .typeSymbolicLink {
            throw CocoaError(.fileWriteNoPermission)
        }
        try data.write(to: url, options: .atomic)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }

    public static func save(config: ConnectorConfig, caDER: Data, token: String) throws {
        try writePrivate(JSONEncoder().encode(config), to: configURL)
        try writePrivate(caDER, to: caURL)
        try saveToken(token)
    }

    public static func load() throws -> (ConnectorConfig, Data, String)? {
        guard let cfg = try? Data(contentsOf: configURL), let ca = try? Data(contentsOf: caURL) else { return nil }
        guard let token = try loadToken() else { return nil }
        return (try JSONDecoder().decode(ConnectorConfig.self, from: cfg), ca, token)
    }

    static func baseQuery() -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }

    static func saveToken(_ token: String) throws {
        SecItemDelete(baseQuery() as CFDictionary)
        var q = baseQuery()
        q[kSecValueData as String] = Data(token.utf8)
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(q as CFDictionary, nil)
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
    }

    static func loadToken() throws -> String? {
        var q = baseQuery()
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &out)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = out as? Data else {
            throw NSError(domain: NSOSStatusErrorDomain, code: Int(status))
        }
        return String(decoding: data, as: UTF8.self)
    }

    /// Pairing configuration only (no Keychain access).
    public static func loadConfig() -> ConnectorConfig? {
        guard let d = try? Data(contentsOf: configURL) else { return nil }
        return try? JSONDecoder().decode(ConnectorConfig.self, from: d)
    }

    public static func forget() {
        PrivateScopeSetting.remove()     // consent never survives unpairing
        SecItemDelete(baseQuery() as CFDictionary)
        try? FileManager.default.removeItem(at: configURL)
        try? FileManager.default.removeItem(at: caURL)
    }
}
