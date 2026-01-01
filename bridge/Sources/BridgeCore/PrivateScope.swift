// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

/// How much of the hidden library the Private gallery may serve (docs/api-reference.md §5a v2). Ordered: off < synthetic < all.
/// - `off`: nothing (the default everywhere).
/// - `synthetic`: only hidden assets on this Mac's allowlist of CloudBridge-generated test assets (PrivateTestKit).
/// - `all`: every hidden asset. Needs BOTH the Mac-local switch and the hub setting.
public enum PrivateScope: String, Codable, CaseIterable, Comparable, Sendable {
    case off, synthetic, all

    var rank: Int { switch self { case .off: return 0; case .synthetic: return 1; case .all: return 2 } }
    public static func < (a: PrivateScope, b: PrivateScope) -> Bool { a.rank < b.rank }

    /// The hub's value from a job (`scope`). Missing or unknown values are `off`: fail closed.
    public static func fromHub(_ value: String?) -> PrivateScope {
        guard let v = value, let s = PrivateScope(rawValue: v) else { return .off }
        return s
    }

    /// The stricter of the hub's scope and the Mac-local scope.
    public static func effective(hub: String?, local: PrivateScope) -> PrivateScope {
        min(fromHub(hub), local)
    }
}

/// Local, user-controlled scope switch for the Private gallery. Changed only on the Mac with
/// `cloudbridge-connector private-gallery scope off|synthetic|all`; the hub cannot change it. `all` additionally
/// needs an explicit acknowledgement argument on the command line. Bound to the pairing it was set for (hub client id
/// + pinned CA): re-pairing, unpairing or another hub voids it.
public enum PrivateScopeSetting {
    public static let allAcknowledgement = "--i-understand-this-exposes-my-real-hidden-library"
    static var url: URL { ConnectorStore.directory.appendingPathComponent("private-scope.json") }
    /// The v1 opt-in file. Never honoured any more; removed whenever the scope is written or reset.
    static var legacyURL: URL { ConnectorStore.directory.appendingPathComponent("private-gallery.json") }

    struct State: Codable, Equatable {
        let scope: PrivateScope; let changedAt: String; let clientID: String; let caSHA256: String
    }

    public enum Failure: Error, CustomStringConvertible, Equatable {
        case notPaired, acknowledgementRequired
        public var description: String {
            switch self {
            case .notPaired: return "not paired: pair the connector before choosing a Private gallery scope"
            case .acknowledgementRequired:
                return "scope 'all' serves your REAL hidden photos; it needs \(PrivateScopeSetting.allAcknowledgement)"
            }
        }
    }

    /// Pure evaluation of a stored state against the current pairing (unit tested). Anything unreadable, unbound or
    /// bound to another pairing is `off`.
    static func resolve(_ data: Data?, config: ConnectorConfig?) -> PrivateScope {
        guard let data, let cfg = config, let s = try? JSONDecoder().decode(State.self, from: data),
              s.clientID == cfg.clientID, s.caSHA256 == cfg.caSHA256 else { return .off }
        return s.scope
    }

    public static var current: PrivateScope {
        resolve(try? Data(contentsOf: url), config: ConnectorStore.loadConfig())
    }

    /// Pure check of a requested change (unit tested).
    static func validate(_ scope: PrivateScope, acknowledged: Bool, paired: Bool) throws {
        if scope == .off { return }
        guard paired else { throw Failure.notPaired }
        if scope == .all && !acknowledged { throw Failure.acknowledgementRequired }
    }

    public static func set(_ scope: PrivateScope, acknowledged: Bool = false) throws {
        let cfg = ConnectorStore.loadConfig()
        try validate(scope, acknowledged: acknowledged, paired: cfg != nil)
        try? FileManager.default.removeItem(at: legacyURL)
        guard let cfg else { remove(); return }
        let state = State(scope: scope, changedAt: ISO.string(Date()), clientID: cfg.clientID, caSHA256: cfg.caSHA256)
        try ConnectorStore.writePrivate(JSONEncoder().encode(state), to: url)
    }

    public static func remove() {
        try? FileManager.default.removeItem(at: url)
        try? FileManager.default.removeItem(at: legacyURL)
    }
}

/// Privacy-safe failure categories of the private path (`[a-z0-9_.#-]{1,64}`, never an identifier).
public enum PrivateError: Error, CustomStringConvertible, Equatable {
    case disabledOnMac, scopeOff, badJob, notFound, busy, videoUnsupported, unavailable, encode, readFailed, tooLarge
    public var description: String {
        switch self {
        case .disabledOnMac: return "private_disabled_on_mac"
        case .scopeOff: return "private_scope_off"
        case .badJob: return "private_bad_job"
        case .notFound: return "asset_not_found"
        case .busy: return "busy"
        case .videoUnsupported: return "video_unsupported"
        case .unavailable: return "media_unavailable"
        case .encode: return "encode_failed"
        case .readFailed: return "read_failed"
        case .tooLarge: return "too_large"
        }
    }
}

/// A validated private relay job (docs/api-reference.md §5a v2). Parsing is pure and fails closed on any inconsistency.
public enum PrivateRequest: Equatable {
    case list(offset: Int, limit: Int)
    case thumb(id: String)
    case preview(id: String)
    case original(id: String, start: Int64, length: Int)

    /// Upper bound of one original chunk the connector will read (the hub's CB_PRIVATE_MAX_BYTES default).
    public static let maxChunk = 8 * 1024 * 1024
    /// Largest accepted `range_start` (2^53, the largest integer every JSON implementation represents exactly).
    public static let maxRangeStart: Int64 = 1 << 53

    public static func parse(kind: String, privateId: String?, offset: Int?, limit: Int?,
                             rangeStart: Int64?, rangeLength: Int?) throws -> PrivateRequest {
        func id() throws -> String {
            guard let p = privateId, PrivateGallery.isValidID(p) else { throw PrivateError.badJob }
            return p
        }
        switch kind {
        case "private.list":
            let o = offset ?? 0, l = limit ?? 200
            guard o >= 0, o <= 999_999_999, (1...500).contains(l) else { throw PrivateError.badJob }
            return .list(offset: o, limit: l)
        case "private.thumb": return .thumb(id: try id())
        case "private.preview": return .preview(id: try id())
        case "private.original":
            guard let s = rangeStart, let l = rangeLength, (0...maxRangeStart).contains(s), (1...maxChunk).contains(l)
            else { throw PrivateError.badJob }
            return .original(id: try id(), start: s, length: l)
        default: throw PrivateError.badJob
        }
    }

    public static func parse(_ job: Job) throws -> PrivateRequest {
        try parse(kind: job.kind, privateId: job.privateId, offset: job.offset, limit: job.limit,
                  rangeStart: job.rangeStart, rangeLength: job.rangeLength)
    }

    /// The byte range to send for `[start, start + length)` of a `total`-byte resource: nil when `start ≥ total`
    /// (the answer is then an empty body with `X-Private-Total`).
    /// Arithmetic is overflow-checked: an overflow or a negative input throws `private_bad_job` (fail closed).
    public static func slice(total: Int64, start: Int64, length: Int) throws -> Range<Int64>? {
        guard total >= 0, start >= 0, length > 0 else { throw PrivateError.badJob }
        let (end, overflow) = start.addingReportingOverflow(Int64(length))
        guard !overflow else { throw PrivateError.badJob }
        guard start < total else { return nil }
        return start..<min(total, end)
    }

    /// Content type for a full-size image whose PhotoKit data UTI is `uti`, or nil if it must be re-encoded as JPEG
    /// (RAW, TIFF, GIF and anything else the phone may not decode).
    public static func imageContentType(uti: String?) -> String? {
        switch uti?.lowercased() {
        case "public.jpeg": return "image/jpeg"
        case "public.heic": return "image/heic"
        case "public.heif": return "image/heif"
        case "public.png": return "image/png"
        default: return nil
        }
    }

    /// Content type for a video file extension (the allowlist of docs/api-reference.md §5a), or nil (unsupported).
    public static func videoContentType(pathExtension ext: String) -> String? {
        switch ext.lowercased() {
        case "mov", "qt": return "video/quicktime"
        case "mp4": return "video/mp4"
        case "m4v": return "video/x-m4v"
        default: return nil
        }
    }
}
