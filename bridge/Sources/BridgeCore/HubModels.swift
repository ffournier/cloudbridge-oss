// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

// Wire models for docs/api-reference.md. Encoded with convertToSnakeCase, decoded with convertFromSnakeCase.

public struct Location: Codable, Equatable { public let lat: Double; public let lon: Double }

/// EXIF detail (docs/api-reference.md §3a). Every field optional; nil fields are omitted on the wire (the hub keeps stored values).
public struct ExifRecord: Codable, Equatable {
    public var make: String?
    public var model: String?
    public var lens: String?
    public var iso: Double?
    public var exposure: Double?
    public var aperture: Double?
    public var focalLength: Double?
    public var focalLength35mm: Double?
    public var exposureBias: Double?
    public var flash: Bool?

    public init(make: String? = nil, model: String? = nil, lens: String? = nil, iso: Double? = nil,
                exposure: Double? = nil, aperture: Double? = nil, focalLength: Double? = nil,
                focalLength35mm: Double? = nil, exposureBias: Double? = nil, flash: Bool? = nil) {
        self.make = make; self.model = model; self.lens = lens; self.iso = iso; self.exposure = exposure
        self.aperture = aperture; self.focalLength = focalLength; self.focalLength35mm = focalLength35mm
        self.exposureBias = exposureBias; self.flash = flash
    }

    public var isEmpty: Bool { self == ExifRecord() }

    // Explicit keys: convertToSnakeCase would turn focalLength35mm into "focal_length35mm". Already-snake keys pass
    // through the strategy unchanged.
    enum CodingKeys: String, CodingKey {
        case make, model, lens, iso, exposure, aperture
        case focalLength = "focal_length", focalLength35mm = "focal_length_35mm", exposureBias = "exposure_bias", flash
    }
}

public struct AssetRecord: Codable, Equatable {
    public let id: String
    public let createdAt: String
    public let mediaType: String
    public let subtypes: [String]
    public let width: Int
    public let height: Int
    public let durationS: Double?
    public let favorite: Bool
    public var filename: String?
    public var uti: String?
    public var fileSize: Int64?
    public let location: Location?
    // Track 2 (docs/api-reference.md §5 "optional viewer fields", §3a). nil = not sent = the hub keeps what it has.
    public var exif: ExifRecord? = nil
    public var modifiedAt: String? = nil
    public var hasAdjustments: Bool? = nil
    public var adjustmentFormat: String? = nil
    public var burstId: String? = nil
    public var representsBurst: Bool? = nil
    public var playbackStyle: String? = nil
    public var sourceType: String? = nil
    public var hasLiveVideo: Bool? = nil
}

public struct AlbumRecord: Codable, Equatable {
    public let id: String
    public let title: String
    public let kind: String
    public let parentId: String?
    public let count: Int
    public let coverId: String?
    /// Track 2: the documented smart album type (docs/api-reference.md §3a), only with kind "smart".
    public var smartType: String? = nil
}

public struct IndexBatch: Encodable {
    public var fullSync = false
    public var assets: [AssetRecord] = []
    public var deletedIds: [String] = []
    public var albums: [AlbumRecord] = []
    public var albumMembers: [String: [String]] = [:]
    public var cursorToken: String?
}

public struct IndexState: Decodable { public let cursorToken: String?; public let assets: Int? }
public struct Heartbeat: Encodable {
    let version: String; let photosAuthorized: Bool; let libraryAvailable: Bool
    /// docs/MODULES.md §3: per-module capability. nil = omitted (the hub keeps the previous reports).
    var modules: [String: ModuleState]? = nil
}
public struct HeartbeatReply: Decodable { public let jobsPending: Int?; public let sweepRequired: Bool? }
public struct MissingThumbs: Decodable { public let ids: [String] }
public struct Job: Decodable {
    public let jobId: String; public let kind: String; public let assetId: String?; public let uploadId: String?
    public let privateId: String?; public let offset: Int?; public let limit: Int?
    // Private gallery v2 (docs/api-reference.md §5a): byte range of a `private.original` job and the hub's scope.
    public var rangeStart: Int64? = nil
    public var rangeLength: Int? = nil
    public var scope: String? = nil
    // Module task entries (docs/api-reference.md §5c): task_id equals job_id; use the task routes, never the job routes.
    public var taskId: String? = nil
    public var module: String? = nil
    public var payload: [String: JSONValue]? = nil
    public var assetIds: [String]? = nil
}
/// POST /connector/tasks/{id}/complete (docs/api-reference.md §5c). `result` must never contain an asset id.
public struct TaskCompletion: Encodable { let ok: Bool; let result: [String: String]?; let error: String? }

/// An arbitrary JSON value (task payloads).
public enum JSONValue: Codable, Equatable, Sendable {
    case string(String), number(Double), bool(Bool), object([String: JSONValue]), array([JSONValue]), null

    public init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let b = try? c.decode(Bool.self) { self = .bool(b) }
        else if let n = try? c.decode(Double.self) { self = .number(n) }
        else if let s = try? c.decode(String.self) { self = .string(s) }
        else if let a = try? c.decode([JSONValue].self) { self = .array(a) }
        else { self = .object(try c.decode([String: JSONValue].self)) }
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .string(let s): try c.encode(s)
        case .number(let n): try c.encode(n)
        case .bool(let b): try c.encode(b)
        case .object(let o): try c.encode(o)
        case .array(let a): try c.encode(a)
        case .null: try c.encodeNil()
        }
    }

    public var stringValue: String? { if case .string(let s) = self { return s }; return nil }
}
public struct PrivateFailure: Encodable { let error: String }
public struct JobList: Decodable { public let jobs: [Job] }
public struct JobCompletion: Encodable { let ok: Bool; let photosAssetId: String?; let error: String? }
public struct Ack: Decodable {}
public struct PairRequest: Encodable { let code: String; let clientName: String; let platform: String; let appVersion: String }
public struct PairReply: Decodable { public let clientId: String; public let role: String; public let token: String }

enum ISO {
    static let formatter: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f
    }()
    static func string(_ d: Date) -> String { formatter.string(from: d) }
}
