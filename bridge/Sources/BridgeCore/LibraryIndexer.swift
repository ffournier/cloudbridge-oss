// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos

/// Maps hub asset IDs back to PhotoKit local identifiers. Rebuilt from the library at startup; never sent anywhere.
public actor AssetMap {
    private var byID: [String: String] = [:]
    public init() {}
    public func set(_ id: String, _ local: String) { byID[id] = local }
    public func remove(_ id: String) { byID[id] = nil }
    public func local(for id: String) -> String? { byID[id] }
    public var count: Int { byID.count }
}

/// Builds index batches from PhotoKit. Hidden assets are excluded: default fetch options never return them, and an
/// asset that becomes hidden is reported to the hub as deleted.
public final class LibraryIndexer: @unchecked Sendable {
    public let map = AssetMap()
    private var rawIDs = Set<String>()
    private var selfieIDs = Set<String>()
    private var longExposureIDs = Set<String>()

    public init() {}

    func refreshSmartSets() {
        func ids(_ subtype: PHAssetCollectionSubtype) -> Set<String> {
            guard let c = PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: subtype, options: nil).firstObject
            else { return [] }
            var s = Set<String>()
            PHAsset.fetchAssets(in: c, options: Self.visibleOnly()).enumerateObjects { a, _, _ in if !a.isHidden { s.insert(a.localIdentifier) } }
            return s
        }
        rawIDs = ids(.smartAlbumRAW)
        selfieIDs = ids(.smartAlbumSelfPortraits)
        // Long Exposure is a Live Photo effect that PHAsset does not expose as a subtype; the documented smart album does.
        longExposureIDs = ids(.smartAlbumLongExposures)
    }

    /// Subtype names sent to the hub (docs/api-reference.md §3 and §3a), from the documented PHAssetMediaSubtype options.
    static func subtypeNames(_ st: PHAssetMediaSubtype) -> [String] {
        var out: [String] = []
        if st.contains(.photoLive) { out.append("live") }
        if st.contains(.photoScreenshot) { out.append("screenshot") }
        if st.contains(.photoHDR) { out.append("hdr") }
        if st.contains(.photoPanorama) { out.append("panorama") }
        if st.contains(.photoDepthEffect) { out.append("portrait") }
        // PHAssetMediaSubtypePhotoAnimation (1 << 6, macOS 10.15+). Its Swift name differs between SDKs (missing as
        // `.photoAnimation` in the macOS 26 SDK), so the raw value keeps the connector building on every SDK.
        if st.contains(PHAssetMediaSubtype(rawValue: 1 << 6)) { out.append("animated") }
        if st.contains(.spatialMedia) { out.append("spatial") }
        if st.contains(.videoHighFrameRate) { out.append("slomo") }
        if st.contains(.videoTimelapse) { out.append("timelapse") }
        if st.contains(.videoCinematic) { out.append("cinematic") }
        if st.contains(.videoScreenRecording) { out.append("screen_recording") }
        return out
    }

    func record(for a: PHAsset) -> AssetRecord {
        var subtypes = Self.subtypeNames(a.mediaSubtypes)
        if rawIDs.contains(a.localIdentifier) { subtypes.append("raw") }
        if selfieIDs.contains(a.localIdentifier) { subtypes.append("selfie") }
        if longExposureIDs.contains(a.localIdentifier) { subtypes.append("long_exposure") }
        let date = a.creationDate ?? a.modificationDate ?? Date(timeIntervalSince1970: 0)
        let loc = a.location.map { Location(lat: $0.coordinate.latitude, lon: $0.coordinate.longitude) }
        var r = AssetRecord(
            id: AssetID.make(a.localIdentifier), createdAt: ISO.string(date),
            mediaType: a.mediaType == .video ? "video" : "image", subtypes: subtypes,
            width: a.pixelWidth, height: a.pixelHeight,
            durationS: a.mediaType == .video ? a.duration : nil, favorite: a.isFavorite,
            filename: nil, uti: nil, fileSize: nil, location: loc)
        // Schema v5 viewer fields (docs/api-reference.md §5), all from documented PHAsset properties; cheap (no resource access).
        r.modifiedAt = a.modificationDate.map(ISO.string)
        r.hasAdjustments = a.hasAdjustments
        r.adjustmentFormat = AssetDetail.adjustmentFormat(a.adjustmentFormatIdentifier)
        r.burstId = AssetDetail.burstID(a.burstIdentifier)
        r.representsBurst = a.burstIdentifier == nil ? nil : a.representsBurst
        r.playbackStyle = AssetDetail.playbackStyle(a.playbackStyle)
        r.sourceType = AssetDetail.sourceType(a.sourceType)
        r.hasLiveVideo = a.mediaSubtypes.contains(.photoLive)
        return r
    }

    /// A full record plus extracted detail, for the detail backfill.
    func record(for a: PHAsset, detail: AssetDetail.Info) -> AssetRecord {
        var r = record(for: a)
        r.filename = detail.filename; r.uti = detail.uti; r.fileSize = detail.fileSize; r.exif = detail.exif
        return r
    }

    /// Fetch options that never return hidden assets. Use for EVERY PhotoKit fetch outside PrivateGallery.
    public static func visibleOnly() -> PHFetchOptions {
        let o = PHFetchOptions()
        o.includeHiddenAssets = false
        return o
    }

    /// Ordinary-namespace ids of every currently hidden asset: the hub must never hold any of them.
    public static func hiddenOrdinaryIDs() -> [String] {
        let o = PHFetchOptions()
        o.includeHiddenAssets = true
        o.predicate = NSPredicate(format: "isHidden == YES")
        var ids: [String] = []
        PHAsset.fetchAssets(with: o).enumerateObjects { a, _, _ in ids.append(AssetID.make(a.localIdentifier)) }
        return ids
    }

    static func allAssetsFetch() -> PHFetchResult<PHAsset> {
        let o = PHFetchOptions()
        o.includeHiddenAssets = false
        o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        o.predicate = NSPredicate(format: "mediaType == %d || mediaType == %d", PHAssetMediaType.image.rawValue, PHAssetMediaType.video.rawValue)
        return PHAsset.fetchAssets(with: o)
    }

    /// Enumerates the whole library in batches of `batchSize` records and fills the ID map.
    public func fullScan(batchSize: Int = 1000, _ send: ([AssetRecord]) async throws -> Void) async throws -> Int {
        refreshSmartSets()
        let all = Self.allAssetsFetch()
        var index = 0
        while index < all.count {
            let end = min(index + batchSize, all.count)
            var batch: [AssetRecord] = []
            var locals: [String] = []
            batch.reserveCapacity(end - index)
            all.enumerateObjects(at: IndexSet(integersIn: index..<end), options: []) { a, _, _ in
                guard !a.isHidden else { return }          // PRIVACY: belt and braces on top of visibleOnly()
                batch.append(self.record(for: a)); locals.append(a.localIdentifier)
            }
            for (rec, local) in zip(batch, locals) { await map.set(rec.id, local) }
            try await send(batch)
            index = end
        }
        return all.count
    }

    /// Albums and folders (user collections only), with member lists.
    public func albums() async -> (albums: [AlbumRecord], members: [String: [String]]) {
        var albums: [AlbumRecord] = []
        var members: [String: [String]] = [:]
        func walk(_ collections: PHFetchResult<PHCollection>, parent: String?) {
            collections.enumerateObjects { c, _, _ in
                if let list = c as? PHCollectionList {
                    let id = AssetID.album(list.localIdentifier)
                    let children = PHCollection.fetchCollections(in: list, options: nil)
                    albums.append(AlbumRecord(id: id, title: list.localizedTitle ?? "", kind: "folder", parentId: parent,
                                              count: children.count, coverId: nil))
                    walk(children, parent: id)
                } else if let album = c as? PHAssetCollection {
                    let id = AssetID.album(album.localIdentifier)
                    let o = Self.visibleOnly()
                    o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
                    let assets = PHAsset.fetchAssets(in: album, options: o)
                    var ids: [String] = []
                    ids.reserveCapacity(assets.count)
                    assets.enumerateObjects { a, _, _ in if !a.isHidden { ids.append(AssetID.make(a.localIdentifier)) } }
                    members[id] = ids
                    // A smart album the user made on the Mac sits among the user collections (subtype Generic).
                    let smart = album.assetCollectionType == .smartAlbum
                    albums.append(AlbumRecord(id: id, title: album.localizedTitle ?? "", kind: smart ? "smart" : "album",
                                              parentId: parent, count: ids.count, coverId: ids.first,
                                              smartType: smart ? "generic" : nil))
                }
            }
        }
        walk(PHCollectionList.fetchTopLevelUserCollections(with: nil), parent: nil)

        // Shared albums (iCloud Shared Albums), when enabled on the Mac.
        PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumCloudShared, options: nil).enumerateObjects { album, _, _ in
            let id = AssetID.album(album.localIdentifier)
            var ids: [String] = []
            PHAsset.fetchAssets(in: album, options: Self.visibleOnly()).enumerateObjects { a, _, _ in
                if !a.isHidden { ids.append(AssetID.make(a.localIdentifier)) }
            }
            members[id] = ids
            albums.append(AlbumRecord(id: id, title: album.localizedTitle ?? "", kind: "shared", parentId: nil,
                                      count: ids.count, coverId: ids.first))
        }

        // Apple's documented smart albums. Hidden, Recently Deleted-like and undocumented subtypes are never exposed;
        // the whole-library album is skipped because "All" is the default library view.
        for (subtype, smartType) in Self.exposedSmartAlbums {
            PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: subtype, options: nil).enumerateObjects { album, _, _ in
                let o = Self.visibleOnly()
                o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
                var ids: [String] = []
                PHAsset.fetchAssets(in: album, options: o).enumerateObjects { a, _, _ in
                    if !a.isHidden { ids.append(AssetID.make(a.localIdentifier)) }
                }
                guard !ids.isEmpty else { return }
                let id = AssetID.album(album.localIdentifier)
                members[id] = ids
                albums.append(AlbumRecord(id: id, title: album.localizedTitle ?? "", kind: "smart", parentId: nil,
                                          count: ids.count, coverId: ids.first, smartType: smartType))
            }
        }
        return (albums, members)
    }

    /// Every documented PHAssetCollectionSubtype smart album, with its docs/api-reference.md §3a `smart_type`. Never included:
    /// `.smartAlbumAllHidden` (the Hidden album), `.smartAlbumUserLibrary` ("All" is the default library view) and
    /// `.smartAlbumGeneric` (user smart albums come from the user collections, see `albums()`).
    static var exposedSmartAlbums: [(PHAssetCollectionSubtype, String)] {
        var list: [(PHAssetCollectionSubtype, String)] = [
            (.smartAlbumFavorites, "favorites"), (.smartAlbumRecentlyAdded, "recently_added"),
            (.smartAlbumVideos, "videos"), (.smartAlbumSelfPortraits, "selfies"),
            (.smartAlbumLivePhotos, "live_photos"), (.smartAlbumDepthEffect, "portrait"),
            (.smartAlbumPanoramas, "panoramas"), (.smartAlbumTimelapses, "timelapses"),
            (.smartAlbumSlomoVideos, "slomo"), (.smartAlbumBursts, "bursts"),
            (.smartAlbumScreenshots, "screenshots"), (.smartAlbumScreenRecordings, "screen_recordings"),
            (.smartAlbumAnimated, "animated"), (.smartAlbumLongExposures, "long_exposures"),
            (.smartAlbumRAW, "raw"), (.smartAlbumCinematic, "cinematic"),
            (.smartAlbumUnableToUpload, "unable_to_upload"),
        ]
        if #available(macOS 15, *) { list.append((.smartAlbumSpatial, "spatial")) }
        return list
    }

    static let neverExposedSmartAlbums: Set<PHAssetCollectionSubtype> = [.smartAlbumAllHidden, .smartAlbumUserLibrary]

    // MARK: Incremental changes (PhotoKit persistent change tokens, macOS 13+)

    public static func encode(token: PHPersistentChangeToken) -> String? {
        (try? NSKeyedArchiver.archivedData(withRootObject: token, requiringSecureCoding: true))?.base64EncodedString()
    }

    public static func decode(token: String) -> PHPersistentChangeToken? {
        guard let d = Data(base64Encoded: token) else { return nil }
        return try? NSKeyedUnarchiver.unarchivedObject(ofClass: PHPersistentChangeToken.self, from: d)
    }

    public var currentToken: PHPersistentChangeToken { PHPhotoLibrary.shared().currentChangeToken }

    /// Returns upserts and deletions since `token`, or nil if the token is no longer valid (caller does a full scan).
    public func changes(since token: PHPersistentChangeToken) async -> (upserts: [AssetRecord], deleted: [String])? {
        guard let result = try? PHPhotoLibrary.shared().fetchPersistentChanges(since: token) else { return nil }
        var touched = Set<String>(), deletedLocal = Set<String>()
        for change in result {
            // A change record that can't be read could hide a hide/unhide: force a full scan instead of skipping it.
            guard let details = try? change.changeDetails(for: .asset) else { return nil }
            touched.formUnion(details.insertedLocalIdentifiers)
            touched.formUnion(details.updatedLocalIdentifiers)
            deletedLocal.formUnion(details.deletedLocalIdentifiers)
        }
        touched.subtract(deletedLocal)
        refreshSmartSets()
        var upserts: [AssetRecord] = []
        var found = Set<String>()
        if !touched.isEmpty {
            // PRIVACY: lookup-by-identifier with nil options DOES return hidden assets (verified 2026-11-26: 7115/7115).
            // Always pass explicit options excluding hidden assets, and double-check isHidden.
            let fetched = PHAsset.fetchAssets(withLocalIdentifiers: Array(touched), options: Self.visibleOnly())
            fetched.enumerateObjects { a, _, _ in
                guard !a.isHidden else { return }
                upserts.append(self.record(for: a)); found.insert(a.localIdentifier)
            }
            for i in 0..<fetched.count {
                let a = fetched.object(at: i)
                if !a.isHidden { await map.set(AssetID.make(a.localIdentifier), a.localIdentifier) }
            }
        }
        // Deleted, or now hidden (no longer returned by a default fetch): remove from the hub.
        let gone = deletedLocal.union(touched.subtracting(found))
        var deleted: [String] = []
        for local in gone { let id = AssetID.make(local); deleted.append(id); await map.remove(id) }
        return (upserts, deleted)
    }

    /// Fills the ID map without sending anything (used when resuming from a stored change token).
    public func rebuildMap() async -> Int {
        let all = Self.allAssetsFetch()
        var pairs: [(String, String)] = []
        pairs.reserveCapacity(all.count)
        all.enumerateObjects { a, _, _ in if !a.isHidden { pairs.append((AssetID.make(a.localIdentifier), a.localIdentifier)) } }
        for (id, local) in pairs { await map.set(id, local) }
        return pairs.count
    }
}
