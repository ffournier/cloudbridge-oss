// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos

/// The connector-local allowlist of synthetic hidden test assets: the ONLY source of what scope `synthetic` may
/// serve (docs/api-reference.md §5a v2). Entries are added exclusively by `PrivateTestKit.create`, i.e. for assets this tool
/// generated itself from synthetic images; it is never derived from the real library. 0600, bound to the pairing.
public enum PrivateAllowlist {
    static var url: URL { ConnectorStore.directory.appendingPathComponent("private-synthetic-allowlist.json") }

    struct State: Codable, Equatable { var locals: [String]; var clientID: String; var caSHA256: String }

    static func decode(_ data: Data?) -> State? {
        data.flatMap { try? JSONDecoder().decode(State.self, from: $0) }
    }

    /// Pure: the identifiers synthetic scope may serve under the current pairing (empty if unbound or rebound).
    static func resolve(_ data: Data?, config: ConnectorConfig?) -> Set<String> {
        guard let s = decode(data), let cfg = config, s.clientID == cfg.clientID, s.caSHA256 == cfg.caSHA256 else { return [] }
        return Set(s.locals)
    }

    /// Identifiers recorded by this tool, whatever the pairing (cleanup only: `private-unhide-all`).
    static func recorded() -> [String] { decode(try? Data(contentsOf: url))?.locals ?? [] }

    public static func current() -> Set<String> {
        resolve(try? Data(contentsOf: url), config: ConnectorStore.loadConfig())
    }

    static func append(_ locals: [String], config: ConnectorConfig) throws {
        var s = decode(try? Data(contentsOf: url)) ?? State(locals: [], clientID: config.clientID, caSHA256: config.caSHA256)
        // A new pairing re-binds the file: earlier entries stay recorded (for cleanup) but synthetic ones keep working
        // only because they are, by construction, CloudBridge-generated assets in the test album.
        s.clientID = config.clientID; s.caSHA256 = config.caSHA256
        for l in locals where !s.locals.contains(l) { s.locals.append(l) }
        try ConnectorStore.writePrivate(JSONEncoder().encode(s), to: url)
    }

    // MARK: Adoption from another connector instance (release 0.4.0, docs/RELEASE_0.4.0.md step e)

    static let fileName = "private-synthetic-allowlist.json"

    /// The allowlist file of instance `name` (nil = the default, production instance).
    static func fileURL(ofInstance name: String?) -> URL {
        ConnectorInstance.directory(base: ConnectorStore.baseDirectory, name: name).appendingPathComponent(fileName)
    }

    public enum AdoptFailure: Error, CustomStringConvertible, Equatable {
        case invalidSource, sameInstance, sourceMissing, nothingToAdopt
        public var description: String {
            switch self {
            case .invalidSource: return "private_adopt_invalid_source (use an instance name, or 'default')"
            case .sameInstance: return "private_adopt_same_instance"
            case .sourceMissing: return "private_adopt_source_missing (no readable allowlist in that instance)"
            case .nothingToAdopt: return "private_adopt_nothing (no recorded asset is still in the test album)"
            }
        }
    }

    /// `"default"` names the unnamed (production) instance; anything else must be a valid instance name.
    /// Returns `.some(nil)` for the default instance, nil when the argument is not acceptable.
    static func sourceInstance(_ argument: String) -> String?? {
        if argument == "default" { return .some(nil) }
        return ConnectorInstance.isValid(argument) ? .some(argument) : nil
    }

    /// Pure (unit tested): which identifiers to adopt. Only identifiers that the source instance recorded (its
    /// allowlist, written exclusively by `PrivateTestKit.create`) AND that are members of the test album right now.
    /// The source file's pairing binding is deliberately ignored (it belongs to the other instance); the result is
    /// re-bound to this instance's pairing by `append`. Order: the source's order; duplicates removed.
    static func adoptable(source: Data?, albumMembers: Set<String>) -> [String] {
        guard let s = decode(source) else { return [] }
        var seen = Set<String>()
        return s.locals.filter { albumMembers.contains($0) && seen.insert($0).inserted }
    }
}

/// Synthetic-only tooling for validating the Private gallery before the real hidden library is ever enabled.
/// - `create` generates images (and optionally one short video) from code (`SyntheticImage`, `SyntheticVideo`),
///   imports them into the album "CloudBridge Private Gallery Test", records them in `PrivateAllowlist`, and hides them;
/// - `unhideAll` unhides only recorded synthetic assets that are still in that album (cleanup);
/// - `list` reports private ids and hidden flags of those assets (no filenames).
/// Every visibility change double-checks: recorded identifier AND member of the test album. Real assets are never
/// touched. This is test tooling run by hand on the Mac; the connector's serving path never calls performChanges.
public enum PrivateTestKit {
    public static let albumTitle = "CloudBridge Private Gallery Test"
    public static let maxPerRun = 10

    static func testAlbum() -> PHAssetCollection? {
        PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumRegular,
                                                options: PhotoLibraryProbe.titleOptions(albumTitle)).firstObject
    }

    /// Recorded identifiers that are verifiably members of the test album (hidden ones included).
    static func verified(_ recorded: Set<String>) -> [PHAsset] {
        guard !recorded.isEmpty, let album = testAlbum() else { return [] }
        let o = PHFetchOptions(); o.includeHiddenAssets = true
        var out: [PHAsset] = []
        PHAsset.fetchAssets(in: album, options: o).enumerateObjects { a, _, _ in
            if recorded.contains(a.localIdentifier) { out.append(a) }
        }
        return out.sorted { $0.localIdentifier < $1.localIdentifier }
    }

    public struct Created { public let privateIDs: [String]; public let videos: Int }

    /// Creates `count` (1…10) synthetic photos, plus one synthetic video if `video`, and hides them.
    public static func create(count: Int, video: Bool) async throws -> Created {
        guard let cfg = ConnectorStore.loadConfig() else { throw PrivateScopeSetting.Failure.notPaired }
        var payloads: [(data: Data?, file: URL?)] = []
        for n in 0..<max(1, min(count, maxPerRun)) {
            payloads.append((try SyntheticImage.makeJPEG(label: "CloudBridge private gallery test #\(n + 1) \(ISO.string(Date()))"), nil))
        }
        var tempVideo: URL?
        if video {
            let url = FileManager.default.temporaryDirectory.appendingPathComponent("cb-synthetic-\(UUID().uuidString).mov")
            try await SyntheticVideo.writeMOV(to: url, label: "CloudBridge private gallery test video")
            tempVideo = url
            payloads.append((nil, url))
        }
        defer { if let t = tempVideo { try? FileManager.default.removeItem(at: t) } }

        var placeholders: [String] = []
        try await PHPhotoLibrary.shared().performChanges {
            let album = testAlbum().flatMap { PHAssetCollectionChangeRequest(for: $0) }
                ?? PHAssetCollectionChangeRequest.creationRequestForAssetCollection(withTitle: albumTitle)
            var created: [PHObjectPlaceholder] = []
            for p in payloads {
                let req = PHAssetCreationRequest.forAsset()
                if let d = p.data { req.addResource(with: .photo, data: d, options: nil) }
                if let f = p.file { req.addResource(with: .video, fileURL: f, options: nil) }
                req.creationDate = Date()
                if let ph = req.placeholderForCreatedAsset { created.append(ph) }
            }
            album.addAssets(created as NSArray)
            placeholders = created.map(\.localIdentifier)
        }
        try PrivateAllowlist.append(placeholders, config: cfg)
        // Hide exactly what was just created and verified in the test album.
        let targets = verified(Set(placeholders))
        guard targets.count == placeholders.count else { throw PrivateError.notFound }
        try await PHPhotoLibrary.shared().performChanges {
            for a in targets { PHAssetChangeRequest(for: a).isHidden = true }
        }
        return Created(privateIDs: targets.map { PrivateGallery.privateID($0.localIdentifier) }, videos: video ? 1 : 0)
    }

    /// Unhides every recorded synthetic test asset (cleanup). Returns how many were changed.
    public static func unhideAll() async throws -> Int {
        let targets = verified(Set(PrivateAllowlist.recorded())).filter(\.isHidden)
        guard !targets.isEmpty else { return 0 }
        try await PHPhotoLibrary.shared().performChanges {
            for a in targets { PHAssetChangeRequest(for: a).isHidden = false }
        }
        return targets.count
    }

    public struct Adopted { public let privateIDs: [String]; public let hidden: Int }

    /// Records, in THIS instance's allowlist, the synthetic test assets another instance already created (for example
    /// the beta instance's, so the production instance serves the same test assets without generating new ones).
    /// Adopts only identifiers recorded in `sourceArgument`'s allowlist that are verifiably members of the test album
    /// "CloudBridge Private Gallery Test". Read-only towards Photos: no performChanges, no hide/unhide, nothing created.
    public static func adopt(from sourceArgument: String) throws -> Adopted {
        guard let cfg = ConnectorStore.loadConfig() else { throw PrivateScopeSetting.Failure.notPaired }
        guard let source = PrivateAllowlist.sourceInstance(sourceArgument) else { throw PrivateAllowlist.AdoptFailure.invalidSource }
        guard source != ConnectorInstance.name else { throw PrivateAllowlist.AdoptFailure.sameInstance }
        let url = PrivateAllowlist.fileURL(ofInstance: source)
        // A regular file only (never follow a symlink planted in place of the allowlist).
        guard let type = try? FileManager.default.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType,
              type == .typeRegular, let data = try? Data(contentsOf: url),
              let recorded = PrivateAllowlist.decode(data)?.locals, !recorded.isEmpty
        else { throw PrivateAllowlist.AdoptFailure.sourceMissing }
        let members = Set(verified(Set(recorded)).map(\.localIdentifier))
        let locals = PrivateAllowlist.adoptable(source: data, albumMembers: members)
        guard !locals.isEmpty else { throw PrivateAllowlist.AdoptFailure.nothingToAdopt }
        try PrivateAllowlist.append(locals, config: cfg)
        let adopted = verified(Set(locals))
        return Adopted(privateIDs: adopted.map { PrivateGallery.privateID($0.localIdentifier) },
                       hidden: adopted.filter(\.isHidden).count)
    }

    public static func list() -> [(id: String, hidden: Bool, video: Bool)] {
        verified(Set(PrivateAllowlist.recorded())).map {
            (PrivateGallery.privateID($0.localIdentifier), $0.isHidden, $0.mediaType == .video)
        }
    }
}
