// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos

/// One hidden asset as the Private gallery sees it. `synthetic` = on the PrivateAllowlist AND in the private test
/// album (both checked every time).
public struct HiddenEntry: Equatable, Sendable {
    public let local: String
    public let createdAt: Date
    public let isVideo: Bool
    public let width: Int
    public let height: Int
    public let duration: Double
    public let isHidden: Bool
    public let synthetic: Bool

    public init(local: String, createdAt: Date, isVideo: Bool, width: Int, height: Int, duration: Double,
                isHidden: Bool, synthetic: Bool) {
        self.local = local; self.createdAt = createdAt; self.isVideo = isVideo; self.width = width; self.height = height
        self.duration = duration; self.isHidden = isHidden; self.synthetic = synthetic
    }
}

/// Read-only access to hidden assets. PhotoKit in production, a fake in tests.
public protocol HiddenLibrary: Sendable {
    /// Hidden assets newest first. Under `.synthetic` the implementation looks ONLY at allowlisted identifiers and
    /// never enumerates the rest of the hidden library.
    func hiddenAssets(scope: PrivateScope, allowlist: Set<String>) -> [HiddenEntry]
    /// Current state of one asset (nil if it no longer exists).
    func entry(local: String, allowlist: Set<String>) -> HiddenEntry?
}

/// Hidden-album access for the Private gallery (docs/api-reference.md §5a v2).
///
/// Guarantees: hidden assets are reached only here, only on request from the hub relay, and only within the effective
/// scope (stricter of the hub's and the Mac-local scope). Private ids live only in this in-memory map (never on disk,
/// never in logs), are namespaced separately from ordinary ids, and every resolution re-checks `isHidden` and the
/// scope. The ordinary indexer, thumbnails and imports never see hidden assets.
public actor PrivateGallery {
    private let library: HiddenLibrary
    private let allowlist: @Sendable () -> Set<String>
    private var byID: [String: String] = [:]          // private id -> localIdentifier (memory only)
    private var mapScope: PrivateScope = .off
    private var lastRefresh: Date?
    private var unknown = Set<String>()               // bounded negative cache
    private var imageCache: (id: String, data: Data, contentType: String, at: Date)?
    private var cacheGeneration: UInt64 = 0
    private var expiryTask: Task<Void, Never>?
    let imageCacheTTL: TimeInterval
    static let refreshInterval: TimeInterval = 10
    static let maxUnknown = 256
    public static let defaultImageCacheTTL: TimeInterval = 30

    public init(library: HiddenLibrary = PhotoKitHiddenLibrary(),
                allowlist: @escaping @Sendable () -> Set<String> = { PrivateAllowlist.current() },
                imageCacheTTL: TimeInterval = PrivateGallery.defaultImageCacheTTL) {
        self.library = library
        self.allowlist = allowlist
        self.imageCacheTTL = imageCacheTTL
    }

    public struct Item: Encodable, Equatable {
        public let id: String; public let createdAt: String; public let mediaType: String
        public let width: Int; public let height: Int; public let durationS: Double?; public let synthetic: Bool

        enum CodingKeys: String, CodingKey { case id, createdAt, mediaType, width, height, durationS, synthetic }
        public func encode(to encoder: Encoder) throws {   // duration_s is always present (null for photos)
            var c = encoder.container(keyedBy: CodingKeys.self)
            try c.encode(id, forKey: .id); try c.encode(createdAt, forKey: .createdAt)
            try c.encode(mediaType, forKey: .mediaType); try c.encode(width, forKey: .width)
            try c.encode(height, forKey: .height)
            if let d = durationS { try c.encode(d, forKey: .durationS) } else { try c.encodeNil(forKey: .durationS) }
            try c.encode(synthetic, forKey: .synthetic)
        }
    }
    /// `scope` is the effective scope this page was produced under (`synthetic` | `all`; `off` only for the empty
    /// page); the hub reports the stricter of its own scope and this one.
    public struct Page: Encodable, Equatable {
        public let items: [Item]; public let total: Int; public let scope: PrivateScope
    }

    public static func isValidID(_ id: String) -> Bool {
        id.range(of: #"^[a-z2-7]{26}$"#, options: .regularExpression) != nil
    }

    public static func privateID(_ local: String) -> String { AssetID.make(local, namespace: "private:") }

    /// Pure admission rule: hidden, and within the scope (synthetic scope admits only synthetic entries).
    public static func admits(_ e: HiddenEntry, scope: PrivateScope) -> Bool {
        guard e.isHidden else { return false }
        switch scope {
        case .off: return false
        case .synthetic: return e.synthetic
        case .all: return true
        }
    }

    private func admitted(_ scope: PrivateScope) -> [HiddenEntry] {
        guard scope != .off else { return [] }
        return library.hiddenAssets(scope: scope, allowlist: allowlist())
            .filter { Self.admits($0, scope: scope) }
    }

    private func refresh(_ entries: [HiddenEntry], scope: PrivateScope) {
        var map: [String: String] = [:]
        for e in entries { map[Self.privateID(e.local)] = e.local }
        byID = map
        mapScope = scope
        unknown.removeAll()
        lastRefresh = Date()
    }

    /// Lists admitted hidden assets newest first and refreshes the in-memory id map.
    public func list(offset: Int, limit: Int, scope: PrivateScope) -> Page {
        guard scope != .off else { clear(); return Page(items: [], total: 0, scope: .off) }
        let all = admitted(scope)
        refresh(all, scope: scope)
        let start = min(max(0, offset), all.count)
        let end = min(start + max(0, min(limit, 500)), all.count)
        let items = all[start..<end].map { e in
            Item(id: Self.privateID(e.local), createdAt: ISO.string(e.createdAt), mediaType: e.isVideo ? "video" : "image",
                 width: e.width, height: e.height, durationS: e.isVideo ? e.duration : nil, synthetic: e.synthetic)
        }
        return Page(items: Array(items), total: all.count, scope: scope)
    }

    /// Resolves a private id to a local identifier, re-checking that the asset is still hidden and within `scope`.
    /// Invalid ids never touch PhotoKit; unknown ids trigger at most one map refresh per `refreshInterval` and are then
    /// remembered in a bounded negative cache.
    public func resolve(_ privateID: String, scope: PrivateScope) -> String? {
        guard scope != .off else { clear(); return nil }
        guard Self.isValidID(privateID) else { return nil }
        if mapScope != scope { byID.removeAll(); unknown.removeAll(); lastRefresh = nil; mapScope = scope }
        guard !unknown.contains(privateID) else { return nil }
        if byID[privateID] == nil {
            let stale = lastRefresh.map { Date().timeIntervalSince($0) >= Self.refreshInterval } ?? true
            if stale { refresh(admitted(scope), scope: scope) }
        }
        guard let local = byID[privateID] else {
            if unknown.count >= Self.maxUnknown { unknown.removeAll() }
            unknown.insert(privateID)
            return nil
        }
        guard let e = library.entry(local: local, allowlist: allowlist()), Self.admits(e, scope: scope) else {
            byID[privateID] = nil
            if imageCache?.id == privateID { dropImage() }
            return nil
        }
        return local
    }

    // MARK: Memory-only full-size image cache (one entry, consecutive range chunks of the same photo)
    //
    // Cleared actively, never only lazily: a timer task drops the entry `imageCacheTTL` after it was stored, and it is
    // also dropped whenever the local scope is read as off, on any job failure, on lock (clear()) and when the asset
    // stops resolving. The buffer is zeroed before release where this actor holds the only reference (best effort:
    // Data is copy-on-write, so bytes already handed to a request are released, not zeroed, when that request ends).

    public func cachedImage(_ privateID: String, now: Date = Date()) -> (data: Data, contentType: String)? {
        guard let c = imageCache else { return nil }
        if now.timeIntervalSince(c.at) >= imageCacheTTL { dropImage(); return nil }
        guard c.id == privateID else { return nil }
        return (c.data, c.contentType)
    }

    public func storeImage(_ privateID: String, data: Data, contentType: String, now: Date = Date()) {
        dropImage()
        cacheGeneration &+= 1
        let generation = cacheGeneration
        imageCache = (privateID, data, contentType, now)
        let ttl = imageCacheTTL
        expiryTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(max(0, ttl) * 1_000_000_000))
            await self?.expire(generation)
        }
    }

    /// True while an image is held (tests and diagnostics; never exposes the bytes or the id).
    public var holdsImage: Bool { imageCache != nil }

    private func expire(_ generation: UInt64) {
        if generation == cacheGeneration { dropImage() }
    }

    /// Drops the cached image and zeroes its buffer. Data has no public uniqueness query: on a buffer still shared with
    /// an in-flight request, resetBytes zeroes a private copy instead (harmless; that request releases its bytes).
    public func dropImage() {
        expiryTask?.cancel(); expiryTask = nil
        guard var c = imageCache else { return }
        imageCache = nil
        c.data.resetBytes(in: 0..<c.data.count)
    }

    public func clear() {
        byID.removeAll(); unknown.removeAll(); lastRefresh = nil; mapScope = .off
        dropImage()
    }
}

/// The documented PhotoKit path to hidden assets: the Hidden smart album (`.smartAlbumAllHidden`) fetched with
/// `includeHiddenAssets = true`, with an `isHidden == YES` predicate fetch as fallback. Read-only.
public struct PhotoKitHiddenLibrary: HiddenLibrary {
    public init() {}

    static func options() -> PHFetchOptions {
        let o = PHFetchOptions()
        o.includeHiddenAssets = true
        o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        return o
    }

    static func syntheticSet(_ allowlist: Set<String>) -> Set<String> {
        guard !allowlist.isEmpty, let album = PrivateTestKit.testAlbum() else { return [] }
        let o = PHFetchOptions(); o.includeHiddenAssets = true
        var out = Set<String>()
        PHAsset.fetchAssets(in: album, options: o).enumerateObjects { a, _, _ in
            if allowlist.contains(a.localIdentifier) { out.insert(a.localIdentifier) }
        }
        return out
    }

    static func entry(_ a: PHAsset, synthetic: Set<String>) -> HiddenEntry {
        HiddenEntry(local: a.localIdentifier,
                    createdAt: a.creationDate ?? a.modificationDate ?? Date(timeIntervalSince1970: 0),
                    isVideo: a.mediaType == .video, width: a.pixelWidth, height: a.pixelHeight, duration: a.duration,
                    isHidden: a.isHidden, synthetic: synthetic.contains(a.localIdentifier))
    }

    public func hiddenAssets(scope: PrivateScope, allowlist: Set<String>) -> [HiddenEntry] {
        let synthetic = Self.syntheticSet(allowlist)
        var out: [HiddenEntry] = []
        switch scope {
        case .off:
            return []
        case .synthetic:
            // Only the allowlisted test assets are fetched; the real hidden library is never enumerated.
            guard !synthetic.isEmpty else { return [] }
            PHAsset.fetchAssets(withLocalIdentifiers: Array(synthetic), options: Self.options()).enumerateObjects { a, _, _ in
                if a.isHidden { out.append(Self.entry(a, synthetic: synthetic)) }
            }
            out.sort { $0.createdAt > $1.createdAt }
        case .all:
            let result: PHFetchResult<PHAsset>
            if let hidden = PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: .smartAlbumAllHidden,
                                                                    options: nil).firstObject {
                result = PHAsset.fetchAssets(in: hidden, options: Self.options())
            } else {
                let o = Self.options(); o.predicate = NSPredicate(format: "isHidden == YES")
                result = PHAsset.fetchAssets(with: o)
            }
            result.enumerateObjects { a, _, _ in
                if a.isHidden { out.append(Self.entry(a, synthetic: synthetic)) }
            }
        }
        return out
    }

    public func entry(local: String, allowlist: Set<String>) -> HiddenEntry? {
        guard let a = Self.asset(local: local) else { return nil }
        let synthetic = allowlist.contains(local) ? Self.syntheticSet([local]) : []
        return Self.entry(a, synthetic: synthetic)
    }

    /// The PHAsset for media requests (hidden assets included; callers resolve through `PrivateGallery` first).
    static func asset(local: String) -> PHAsset? {
        let o = PHFetchOptions(); o.includeHiddenAssets = true
        return PHAsset.fetchAssets(withLocalIdentifiers: [local], options: o).firstObject
    }
}
