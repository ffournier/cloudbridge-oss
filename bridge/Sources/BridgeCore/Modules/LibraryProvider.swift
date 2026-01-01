// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

/// Connector provider of the hub's built-in `library` module (docs/api-reference.md §3a/§5c). Read-only: it fetches bytes
/// with documented PhotoKit APIs (PHAssetResourceManager, PHImageManager) and never changes the library.
///
/// - `library.fetch_live` `{"version":"current|original"}`: a Live Photo's paired video.
/// - `library.fetch_variant` `{"variant":"original_current|preview_original"}`: the full-size edited file, or a
///   ≈1600 px JPEG of the unedited original.
///
/// Every task names exactly one asset. Hidden assets are never served: the asset map only holds visible assets,
/// MediaWorker fetches with `includeHiddenAssets = false`, and visibility is re-checked right before upload.
public final class LibraryProvider: ModuleProvider, @unchecked Sendable {
    public let moduleID = "library"
    public let readActions: Set<String> = ["fetch_live", "fetch_variant"]
    public static let version = "1"
    let map: AssetMap
    let media: MediaWorker

    public init(map: AssetMap, media: MediaWorker) {
        self.map = map
        self.media = media
    }

    public func state() async -> ModuleState {
        ModuleState(available: true, authorized: true, reason: nil, version: Self.version)
    }

    enum Request: Equatable {
        case live(current: Bool)
        case originalCurrent
        case previewOriginal
    }

    /// Validates the task before touching PhotoKit (payloads come from the hub; anything unexpected is refused).
    static func parse(_ task: ModuleTask) throws -> (Request, String) {
        guard task.assetIds.count == 1, let id = task.assetIds.first,
              id.range(of: "^[a-z2-7]{26}$", options: .regularExpression) != nil else { throw ModuleTaskError.invalidPayload }
        switch task.action {
        case "fetch_live":
            switch task.payload["version"]?.stringValue ?? "current" {
            case "current": return (.live(current: true), id)
            case "original": return (.live(current: false), id)
            default: throw ModuleTaskError.invalidPayload
            }
        case "fetch_variant":
            switch task.payload["variant"]?.stringValue {
            case "original_current": return (.originalCurrent, id)
            case "preview_original": return (.previewOriginal, id)
            default: throw ModuleTaskError.invalidPayload
            }
        default:
            throw ModuleTaskError.actionNotAllowed
        }
    }

    public func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome {
        let (request, id) = try Self.parse(task)
        guard let local = await map.local(for: id) else { throw MediaError.assetNotFound }
        switch request {
        case .live(let current):
            let f = try await media.liveVideo(local: local, current: current)
            return try visibleOrDiscard(local, f.url, .content(file: f.url, mime: f.mime, sha256: f.sha256, result: nil))
        case .originalCurrent:
            let f = try await media.currentOriginal(local: local)
            return try visibleOrDiscard(local, f.url, .content(file: f.url, mime: f.mime, sha256: f.sha256,
                                                               result: Self.filenameResult(f.filename)))
        case .previewOriginal:
            let jpeg = try await media.previewOriginal(local: local)
            let (url, sha) = try media.temporaryFile(jpeg)
            return try visibleOrDiscard(local, url, .content(file: url, mime: "image/jpeg", sha256: sha, result: nil))
        }
    }

    /// Hidden while the bytes were produced: discard them, never upload.
    private func visibleOrDiscard(_ local: String, _ file: URL, _ outcome: ModuleTaskOutcome) throws -> ModuleTaskOutcome {
        guard media.stillVisible(local) else { media.discard(file); throw MediaError.assetNotFound }
        return outcome
    }

    /// The filename for Content-Disposition, path components and control characters removed.
    static func filenameResult(_ name: String) -> [String: String]? {
        let base = (name as NSString).lastPathComponent.filter { !$0.isNewline && $0 != "\"" && !($0.asciiValue.map { $0 < 32 } ?? false) }
        let trimmed = String(base.prefix(255))
        return trimmed.isEmpty || trimmed.hasPrefix(".") ? nil : ["filename": trimmed]
    }
}
