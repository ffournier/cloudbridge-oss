// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import CryptoKit

// The Mac-side switch and journal that any future write-back depends on (docs/api-reference.md §7a). No write-back action
// exists: the switch is read by nothing that changes the library, and `ModuleProvider` cannot declare a write action.
// The journal already records the one PhotoKit change the connector makes today: the camera-backup import.

/// The owner's local opt-in for write-back on this Mac. OFF by default; the hub cannot change it. Bound to the pairing
/// it was given for (hub client id + pinned CA), like the Private gallery switch: re-pairing or another hub voids it.
public enum WriteBackSetting {
    /// Not yet validated against an isolated test library, so write-back ships DISABLED in this
    /// release. A compile-time constant, not a setting: while it is false the switch can be turned off but never on,
    /// and `isEnabled` is false whatever is stored on disk, in every connector instance.
    public static let availableInThisRelease = false

    static var defaultURL: URL { ConnectorStore.directory.appendingPathComponent("write-back.json") }
    struct State: Codable { let enabled: Bool; let changedAt: String; let clientID: String; let caSHA256: String }

    public static var isEnabled: Bool { isEnabled(at: defaultURL, config: ConnectorStore.loadConfig()) }

    static func isEnabled(at url: URL, config: ConnectorConfig?, available: Bool = availableInThisRelease) -> Bool {
        guard available, let cfg = config, let d = try? Data(contentsOf: url),
              let s = try? JSONDecoder().decode(State.self, from: d), s.enabled else { return false }
        return s.clientID == cfg.clientID && s.caSHA256 == cfg.caSHA256
    }

    public static func set(_ enabled: Bool) throws { try set(enabled, at: defaultURL, config: ConnectorStore.loadConfig()) }

    static func set(_ enabled: Bool, at url: URL, config: ConnectorConfig?, available: Bool = availableInThisRelease) throws {
        if enabled && !available { throw WriteBackError.disabledInThisRelease }
        guard let cfg = config else {
            if enabled { throw HubError.http(412, "not paired: pair the connector before enabling write-back") }
            try? FileManager.default.removeItem(at: url); return
        }
        let state = State(enabled: enabled, changedAt: ISO.string(Date()), clientID: cfg.clientID, caSHA256: cfg.caSHA256)
        let data = try JSONEncoder().encode(state)
        if url == defaultURL { try ConnectorStore.writePrivate(data, to: url) }
        else { try data.write(to: url, options: .atomic); try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path) }
    }

    public static func remove() { try? FileManager.default.removeItem(at: defaultURL) }
}

public enum WriteBackError: Error, CustomStringConvertible, Equatable {
    case disabledInThisRelease
    public var description: String { "write_back_disabled_in_this_release" }
}

public enum JournalError: Error, CustomStringConvertible, Equatable {
    case unavailable, unsafePath, ioFailure(Int32), broken(line: Int)
    public var description: String {
        switch self {
        case .unavailable: return "journal_unavailable"
        case .unsafePath: return "journal_unsafe_path"
        case .ioFailure(let e): return "journal_io_\(e)"
        case .broken(let line): return "journal_broken_at_\(line)"
        }
    }
}

/// Append-only, hash-chained record of every change the connector makes to Apple Photos. It lives only on the Mac
/// (Application Support, mode 0600) and is never sent anywhere. Entries carry hub ids, hashes and short categories only:
/// never PhotoKit identifiers, filenames, locations or image data.
///
/// Each line is one JSON object; `prev` is the SHA-256 of the previous line (64 zeros for the first), so any edit,
/// deletion or reordering is detected by `verify`. The file is opened with O_APPEND and never rewritten or truncated.
/// Opening a journal whose chain is broken fails, so nothing that needs the journal can run until the owner looks at it.
public actor Journal {
    public struct Entry: Codable, Equatable, Sendable {
        public let seq: Int
        public let at: String
        public let action: String          // e.g. "import"
        public let phase: String           // "intent" (before the change) or "outcome" (after)
        public let ref: String?            // hub job/task/upload id
        public let assetIds: [String]?     // hub asset ids
        public let detail: [String: String]?
        public let outcome: String?        // "ok" or a short error category (outcome phase only)
        public let prev: String

        enum CodingKeys: String, CodingKey {
            case seq, at, action, phase, ref, detail, outcome, prev
            case assetIds = "asset_ids"
        }
    }

    public static var defaultURL: URL { ConnectorStore.directory.appendingPathComponent("photos-journal.jsonl") }
    static let genesis = String(repeating: "0", count: 64)

    public nonisolated let url: URL
    private var lastHash: String
    private var lastSeq: Int

    public init(url: URL = Journal.defaultURL) throws {
        self.url = url
        let dir = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        if let type = try? FileManager.default.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType,
           type != .typeRegular { throw JournalError.unsafePath }
        let (count, hash) = try Self.verify(url: url)
        lastSeq = count
        lastHash = hash
    }

    /// Checks the whole chain. Returns (entries, hash of the last line). A missing file is an empty journal.
    @discardableResult
    public static func verify(url: URL) throws -> (Int, String) {
        guard let data = FileManager.default.contents(atPath: url.path) else { return (0, genesis) }
        var prev = genesis
        var n = 0
        let decoder = JSONDecoder()
        for raw in data.split(separator: UInt8(ascii: "\n"), omittingEmptySubsequences: true) {
            n += 1
            guard let e = try? decoder.decode(Entry.self, from: Data(raw)), e.seq == n, e.prev == prev else {
                throw JournalError.broken(line: n)
            }
            prev = SHA256Hex.of(Data(raw))
        }
        if let last = data.last, last != UInt8(ascii: "\n") { throw JournalError.broken(line: n) }  // torn last write
        return (n, prev)
    }

    public var count: Int { lastSeq }

    @discardableResult
    public func append(action: String, phase: String, ref: String? = nil, assetIds: [String]? = nil,
                       detail: [String: String]? = nil, outcome: String? = nil) throws -> Entry {
        let entry = Entry(seq: lastSeq + 1, at: ISO.string(Date()), action: action, phase: phase, ref: ref,
                          assetIds: assetIds, detail: detail, outcome: outcome, prev: lastHash)
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        let line = try enc.encode(entry)
        let fd = open(url.path, O_WRONLY | O_APPEND | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0o600)
        guard fd >= 0 else { throw JournalError.ioFailure(errno) }
        defer { close(fd) }
        var bytes = line
        bytes.append(UInt8(ascii: "\n"))
        let written = bytes.withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
        guard written == bytes.count else { throw JournalError.ioFailure(errno) }
        guard fsync(fd) == 0 else { throw JournalError.ioFailure(errno) }
        lastSeq = entry.seq
        lastHash = SHA256Hex.of(line)
        return entry
    }
}
