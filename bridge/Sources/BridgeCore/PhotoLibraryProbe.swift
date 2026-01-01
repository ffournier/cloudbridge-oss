// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import AppKit
import Photos
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers

/// Feasibility checks against the real Apple Photos library, using PhotoKit only.
/// Privacy: reports counts, sizes and timings. It never prints filenames, identifiers of
/// existing assets, locations or image content.
public final class PhotoLibraryProbe {
    public init() {}

    public enum ProbeError: Error, CustomStringConvertible {
        case notAuthorized(PHAuthorizationStatus)
        case importFailed(String)
        public var description: String {
            switch self {
            case .notAuthorized(let s): return "Photos access not granted (status \(s.rawValue))"
            case .importFailed(let m): return "Import failed: \(m)"
            }
        }
    }

    public func authorize() async throws {
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard status == .authorized else { throw ProbeError.notAuthorized(status) }
    }

    public struct LibraryCounts: Codable {
        public let images: Int
        public let videos: Int
        public let livePhotos: Int
        public let screenshots: Int
        public let raw: Int
        /// Whether PhotoKit exposes any hidden asset on this Mac. Deliberately a boolean, never a count.
        public let hiddenAssetsVisibleToPhotoKit: Bool
        public let userAlbums: Int
        public let folders: Int
        public let fetchMilliseconds: Int
    }

    public func counts() -> LibraryCounts {
        let start = Date()
        let images = PHAsset.fetchAssets(with: .image, options: nil).count
        let videos = PHAsset.fetchAssets(with: .video, options: nil).count

        func subtypeCount(_ subtype: PHAssetMediaSubtype) -> Int {
            let o = PHFetchOptions()
            o.predicate = NSPredicate(format: "(mediaSubtypes & %d) != 0", subtype.rawValue)
            return PHAsset.fetchAssets(with: o).count
        }
        let raw = PHAssetCollection.fetchAssetCollections(with: .smartAlbum, subtype: .smartAlbumRAW, options: nil)
            .firstObject.map { PHAsset.fetchAssets(in: $0, options: nil).count } ?? 0

        // Hidden assets: only counted, never fetched further. Shows whether PhotoKit exposes them on this Mac.
        let hiddenOpts = PHFetchOptions()
        hiddenOpts.includeHiddenAssets = true
        hiddenOpts.predicate = NSPredicate(format: "isHidden == YES")
        hiddenOpts.fetchLimit = 1
        let hidden = PHAsset.fetchAssets(with: hiddenOpts).count > 0

        let albums = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumRegular, options: nil).count
        let folders = PHCollectionList.fetchCollectionLists(with: .folder, subtype: .regularFolder, options: nil).count

        return LibraryCounts(
            images: images, videos: videos,
            livePhotos: subtypeCount(.photoLive), screenshots: subtypeCount(.photoScreenshot), raw: raw,
            hiddenAssetsVisibleToPhotoKit: hidden, userAlbums: albums, folders: folders,
            fetchMilliseconds: Int(Date().timeIntervalSince(start) * 1000))
    }

    public struct PaginationTiming: Codable {
        public let pageSize: Int
        public let pages: Int
        public let totalMilliseconds: Int
    }

    /// Walks the whole library's metadata in pages (creationDate, size, type) without loading pixels.
    public func paginate(pageSize: Int = 500) -> PaginationTiming {
        let start = Date()
        let o = PHFetchOptions()
        o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        let all = PHAsset.fetchAssets(with: o)
        var pages = 0
        var index = 0
        var checksum = 0
        while index < all.count {
            let end = min(index + pageSize, all.count)
            all.enumerateObjects(at: IndexSet(integersIn: index..<end), options: []) { asset, _, _ in
                checksum &+= asset.pixelWidth &+ asset.pixelHeight
                _ = asset.creationDate
            }
            pages += 1
            index = end
        }
        _ = checksum
        return PaginationTiming(pageSize: pageSize, pages: pages, totalMilliseconds: Int(Date().timeIntervalSince(start) * 1000))
    }

    public struct RetrievalSample: Codable {
        public let sampled: Int
        public let localOriginals: Int
        public let cloudOnlyOriginals: Int
        public let cloudFetchSucceeded: Int
        public let cloudFetchMillisecondsMedian: Int?
        public let thumbnailMillisecondsMedian: Int?
    }

    /// For the N most recent images: is the original local, and can an iCloud-only original be fetched on demand?
    /// Bytes are discarded immediately; nothing is written to disk.
    public func retrievalSample(limit: Int = 20, fetchCloud: Bool = true) async -> RetrievalSample {
        let o = PHFetchOptions()
        o.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        o.fetchLimit = limit
        let assets = PHAsset.fetchAssets(with: .image, options: o)
        var local = 0, cloudOnly = 0, cloudOK = 0
        var cloudTimes: [Int] = [], thumbTimes: [Int] = []

        for i in 0..<assets.count {
            let asset = assets.object(at: i)
            let t0 = Date()
            if await thumbnail(asset) { thumbTimes.append(Int(Date().timeIntervalSince(t0) * 1000)) }

            let (data, inCloud) = await original(asset, network: false)
            if data != nil { local += 1; continue }
            if inCloud { cloudOnly += 1 } else { continue }
            guard fetchCloud else { continue }
            let t1 = Date()
            let (cloudData, _) = await original(asset, network: true)
            if cloudData != nil {
                cloudOK += 1
                cloudTimes.append(Int(Date().timeIntervalSince(t1) * 1000))
            }
        }
        func median(_ a: [Int]) -> Int? { a.isEmpty ? nil : a.sorted()[a.count / 2] }
        return RetrievalSample(sampled: assets.count, localOriginals: local, cloudOnlyOriginals: cloudOnly,
                               cloudFetchSucceeded: cloudOK, cloudFetchMillisecondsMedian: median(cloudTimes),
                               thumbnailMillisecondsMedian: median(thumbTimes))
    }

    private func thumbnail(_ asset: PHAsset, timeout: TimeInterval = 30) async -> Bool {
        await withCheckedContinuation { cont in
            let once = ResumeOnce(cont)
            let o = PHImageRequestOptions()
            // .fastFormat may deliver only a result flagged degraded; .highQualityFormat delivers exactly one final image.
            o.deliveryMode = .highQualityFormat
            o.resizeMode = .fast
            o.isNetworkAccessAllowed = true
            o.isSynchronous = false
            let requestID = PHImageManager.default().requestImage(for: asset, targetSize: CGSize(width: 256, height: 256),
                                                                  contentMode: .aspectFill, options: o) { image, info in
                let cancelled = (info?[PHImageCancelledKey] as? Bool) ?? false
                let failed = info?[PHImageErrorKey] != nil
                let degraded = (info?[PHImageResultIsDegradedKey] as? Bool) ?? false
                if cancelled || failed { once.resume(false); return }
                if !degraded { once.resume(image != nil) }
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                if once.resume(false) { PHImageManager.default().cancelImageRequest(requestID) }
            }
        }
    }

    private func original(_ asset: PHAsset, network: Bool) async -> (Data?, Bool) {
        await withCheckedContinuation { cont in
            let o = PHImageRequestOptions()
            o.version = .original
            o.deliveryMode = .highQualityFormat
            o.isNetworkAccessAllowed = network
            PHImageManager.default().requestImageDataAndOrientation(for: asset, options: o) { data, _, _, info in
                let inCloud = (info?[PHImageResultIsInCloudKey] as? Bool) ?? false
                cont.resume(returning: (data, inCloud))
            }
        }
    }

    public struct ImportResult: Codable {
        public let localIdentifier: String
        public let album: String
        public let sha256: String
        public let confirmedInLibrary: Bool
    }

    /// Imports one synthetic, generated JPEG into the album `albumName` via PHAssetCreationRequest.
    /// Never touches existing assets.
    public func importSyntheticPhoto(albumName: String = "CloudBridge Test") async throws -> ImportResult {
        let jpeg = try SyntheticImage.makeJPEG(label: "CloudBridge synthetic test \(ISO8601DateFormatter().string(from: Date()))")
        let digest = SHA256Hex.of(jpeg)
        var placeholderID: String?

        try await PHPhotoLibrary.shared().performChanges {
            let req = PHAssetCreationRequest.forAsset()
            let opts = PHAssetResourceCreationOptions()
            opts.originalFilename = "cloudbridge-synthetic-\(digest.prefix(12)).jpg"
            req.addResource(with: .photo, data: jpeg, options: opts)
            req.creationDate = Date()
            guard let placeholder = req.placeholderForCreatedAsset else { return }
            placeholderID = placeholder.localIdentifier

            let existing = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumRegular, options: Self.titleOptions(albumName))
            if let album = existing.firstObject {
                PHAssetCollectionChangeRequest(for: album)?.addAssets([placeholder] as NSArray)
            } else {
                PHAssetCollectionChangeRequest.creationRequestForAssetCollection(withTitle: albumName)
                    .addAssets([placeholder] as NSArray)
            }
        }
        guard let id = placeholderID else { throw ProbeError.importFailed("no placeholder") }
        let confirmed = PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).count == 1
        return ImportResult(localIdentifier: id, album: albumName, sha256: digest, confirmedInLibrary: confirmed)
    }

    static func titleOptions(_ title: String) -> PHFetchOptions {
        let o = PHFetchOptions()
        o.predicate = NSPredicate(format: "title == %@", title)
        return o
    }
}
