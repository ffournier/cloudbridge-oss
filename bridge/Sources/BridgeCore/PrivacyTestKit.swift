// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos
import CryptoKit

/// Test-only tooling for the privacy regression suite. It acts ONLY on synthetic assets it created itself:
/// - `create` imports generated JPEGs into the album "CloudBridge Privacy Test" and records their local identifiers
///   in a 0600 state file;
/// - `hide` / `unhide` change visibility only for recorded assets that are still in that album (double-checked);
/// - `fingerprint` hashes metadata of every non-test asset so a before/after comparison proves no real asset was
///   modified or deleted. Only counts and digests are printed; per-asset data stays in a 0600 file on this Mac.
public enum PrivacyTestKit {
    public static let albumTitle = "CloudBridge Privacy Test"
    static var stateURL: URL { ConnectorStore.directory.appendingPathComponent("privacy-test-assets.json") }

    struct State: Codable { var locals: [String] }

    static func load() -> State {
        (try? Data(contentsOf: stateURL)).flatMap { try? JSONDecoder().decode(State.self, from: $0) } ?? State(locals: [])
    }
    static func save(_ s: State) throws { try ConnectorStore.writePrivate(JSONEncoder().encode(s), to: stateURL) }

    static func testAlbum() -> PHAssetCollection? {
        PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumRegular,
                                                options: PhotoLibraryProbe.titleOptions(albumTitle)).firstObject
    }

    /// Recorded synthetic assets that are verifiably still in the test album (hidden ones included).
    static func verifiedTestAssets() -> [PHAsset] {
        let recorded = Set(load().locals)
        guard let album = testAlbum(), !recorded.isEmpty else { return [] }
        let o = PHFetchOptions(); o.includeHiddenAssets = true
        var out: [PHAsset] = []
        PHAsset.fetchAssets(in: album, options: o).enumerateObjects { a, _, _ in
            if recorded.contains(a.localIdentifier) { out.append(a) }
        }
        return out.sorted { $0.localIdentifier < $1.localIdentifier }
    }

    /// Imports `count` synthetic photos into the test album. Returns their ordinary-namespace hub ids.
    public static func create(count: Int) async throws -> [String] {
        var state = load()
        var created: [String] = []
        for n in 0..<max(1, min(count, 10)) {
            let jpeg = try SyntheticImage.makeJPEG(label: "CloudBridge privacy test #\(n + 1) \(ISO.string(Date()))")
            var placeholder: String?
            try await PHPhotoLibrary.shared().performChanges {
                let req = PHAssetCreationRequest.forAsset()
                req.addResource(with: .photo, data: jpeg, options: nil)
                req.creationDate = Date()
                guard let p = req.placeholderForCreatedAsset else { return }
                placeholder = p.localIdentifier
                if let album = testAlbum() {
                    PHAssetCollectionChangeRequest(for: album)?.addAssets([p] as NSArray)
                } else {
                    PHAssetCollectionChangeRequest.creationRequestForAssetCollection(withTitle: albumTitle).addAssets([p] as NSArray)
                }
            }
            if let p = placeholder { state.locals.append(p); created.append(AssetID.make(p)) }
        }
        try save(state)
        return created
    }

    /// Sets isHidden on verified synthetic test assets only. `index` nil = all of them.
    public static func setHidden(_ hidden: Bool, index: Int?) async throws -> [String] {
        let assets = verifiedTestAssets()
        let targets = index.map { i in i >= 0 && i < assets.count ? [assets[i]] : [] } ?? assets
        guard !targets.isEmpty else { return [] }
        try await PHPhotoLibrary.shared().performChanges {
            for a in targets { PHAssetChangeRequest(for: a).isHidden = hidden }
        }
        return targets.map { AssetID.make($0.localIdentifier) }
    }

    public static func list() -> [(id: String, hidden: Bool)] {
        verifiedTestAssets().map { (AssetID.make($0.localIdentifier), $0.isHidden) }
    }

    // MARK: Library fingerprint (excludes synthetic test assets)

    public struct Fingerprint { public let assets: Int; public let digest: String }

    /// Per-asset entry: `m` = digest of content metadata (type, size, dates), `f` = visibility+favorite flags.
    struct Entry: Codable, Equatable { let m: String; let f: String }

    /// Fingerprint files live only in the private CloudBridge directory; callers pass a bare file name.
    public static func fingerprintURL(_ name: String) throws -> URL {
        guard name.range(of: #"^[A-Za-z0-9._-]{1,64}$"#, options: .regularExpression) != nil, !name.hasPrefix(".") else {
            throw CocoaError(.fileWriteInvalidFileName)
        }
        return ConnectorStore.directory.appendingPathComponent(name)
    }

    /// Fingerprints every asset (hidden included) except the synthetic test assets. Keys are hashed ids (never raw
    /// PhotoKit identifiers); the file is 0600 in the private directory.
    public static func fingerprint(name: String) throws -> Fingerprint {
        let exclude = Set(load().locals)
        let o = PHFetchOptions(); o.includeHiddenAssets = true
        var rows: [String: Entry] = [:]
        PHAsset.fetchAssets(with: o).enumerateObjects { a, _, _ in
            guard !exclude.contains(a.localIdentifier) else { return }
            let meta = [String(a.mediaType.rawValue), String(a.pixelWidth), String(a.pixelHeight),
                        String(a.creationDate?.timeIntervalSince1970 ?? 0),
                        String(a.modificationDate?.timeIntervalSince1970 ?? 0)].joined(separator: "|")
            rows[AssetID.make(a.localIdentifier, namespace: "fingerprint:")] =
                Entry(m: SHA256Hex.of(Data(meta.utf8)), f: (a.isHidden ? "h" : "v") + (a.isFavorite ? "f" : "-"))
        }
        try ConnectorStore.writePrivate(JSONEncoder().encode(rows), to: fingerprintURL(name))
        let digest = SHA256Hex.of(Data(rows.keys.sorted().map { "\($0)=\(rows[$0]!.m)\(rows[$0]!.f)" }
            .joined(separator: "\n").utf8))
        return Fingerprint(assets: rows.count, digest: digest)
    }

    public struct FingerprintDiff {
        public let before: Int; public let after: Int; public let removed: Int; public let added: Int
        public let metadataChanged: Int; public let flagsChanged: Int
        /// Removals or visibility/favorite changes on real assets are failures; metadata-only changes (iCloud can
        /// touch modificationDate) are reported but not fatal.
        public var failed: Bool { removed > 0 || flagsChanged > 0 }
        /// Flag transitions as "before→after" (v/h = visible/hidden, f/- = favorite) with counts; no identifiers.
        public var transitions: [String: Int] = [:]
    }

    /// Safe to print: a run-local index and the transition. Hub ids and filenames stay in the 0600 details file.
    public struct FlagChangeEvidence { public let index: Int; public let transition: String }

    /// Identifies the real assets whose visibility/favorite flags changed between two fingerprints. Returns opaque
    /// hub ids + transitions (safe to print) and writes human-checkable details (filename, capture date, current
    /// flags) ONLY to a 0600 file in the private directory, for the user to verify in Photos.
    public static func explainFlags(_ a: String, _ b: String, detailsName: String) throws -> [FlagChangeEvidence] {
        let x = try JSONDecoder().decode([String: Entry].self, from: Data(contentsOf: fingerprintURL(a)))
        let y = try JSONDecoder().decode([String: Entry].self, from: Data(contentsOf: fingerprintURL(b)))
        let changed = Set(x.keys).intersection(y.keys).filter { x[$0]!.f != y[$0]!.f }
        guard !changed.isEmpty else { return [] }
        let o = PHFetchOptions(); o.includeHiddenAssets = true
        var found: [String: PHAsset] = [:]
        PHAsset.fetchAssets(with: o).enumerateObjects { asset, _, stop in
            let k = AssetID.make(asset.localIdentifier, namespace: "fingerprint:")
            if changed.contains(k) { found[k] = asset; if found.count == changed.count { stop.pointee = true } }
        }
        var lines: [String] = ["CloudBridge favourite/visibility change evidence — private, do not share", ""]
        var out: [FlagChangeEvidence] = []
        let df = ISO8601DateFormatter()
        for k in changed.sorted() {
            let t = "\(x[k]!.f)→\(y[k]!.f)"
            guard let asset = found[k] else { lines.append("unresolved: \(t)"); continue }
            let hubID = AssetID.make(asset.localIdentifier)
            // Never resolve the filename of a hidden asset.
            let name = asset.isHidden ? "(hidden asset — filename not read)"
                : (PHAssetResource.assetResources(for: asset).first?.originalFilename ?? "?")
            lines.append("#\(out.count + 1) transition: \(t)")
            lines.append("filename: \(name)")
            lines.append("captured: \(asset.creationDate.map { df.string(from: $0) } ?? "?")")
            lines.append("modified: \(asset.modificationDate.map { df.string(from: $0) } ?? "?")")
            lines.append("now: favorite=\(asset.isFavorite) hidden=\(asset.isHidden)")
            lines.append("hub id: \(hubID)")
            lines.append("")
            out.append(FlagChangeEvidence(index: out.count + 1, transition: t))
        }
        try ConnectorStore.writePrivate(Data(lines.joined(separator: "\n").utf8), to: fingerprintURL(detailsName))
        return out
    }

    public static func compare(_ a: String, _ b: String) throws -> FingerprintDiff {
        let x = try JSONDecoder().decode([String: Entry].self, from: Data(contentsOf: fingerprintURL(a)))
        let y = try JSONDecoder().decode([String: Entry].self, from: Data(contentsOf: fingerprintURL(b)))
        let common = Set(x.keys).intersection(y.keys)
        let flagged = common.filter { x[$0]!.f != y[$0]!.f }
        var d = FingerprintDiff(before: x.count, after: y.count,
                                removed: Set(x.keys).subtracting(y.keys).count, added: Set(y.keys).subtracting(x.keys).count,
                                metadataChanged: common.filter { x[$0]!.m != y[$0]!.m }.count,
                                flagsChanged: flagged.count)
        for k in flagged { d.transitions["\(x[k]!.f)→\(y[k]!.f)", default: 0] += 1 }
        return d
    }
}
