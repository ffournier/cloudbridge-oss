// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import AppKit
import AVFoundation
import Photos
import ImageIO
import UniformTypeIdentifiers
import CryptoKit

/// Persistent record of imports, keyed by SHA-256 of the uploaded file, so a replayed import job never creates a
/// duplicate asset. Stored 0600 in Application Support.
public actor ImportLedger {
    private var entries: [String: String] = [:]   // sha256 -> PhotoKit localIdentifier
    private let url: URL

    public init(url: URL = ConnectorStore.directory.appendingPathComponent("import-ledger.json")) {
        self.url = url
        if let d = try? Data(contentsOf: url), let e = try? JSONDecoder().decode([String: String].self, from: d) { entries = e }
    }
    public func local(for sha: String) -> String? { entries[sha] }
    public func record(sha: String, local: String) throws {
        entries[sha] = local
        try ConnectorStore.writePrivate(JSONEncoder().encode(entries), to: url)
    }
}

public enum MediaError: Error, CustomStringConvertible {
    case assetNotFound, noImage, encode, noResource, hashMismatch, importFailed(String), unconfirmed
    public var description: String {
        switch self {
        case .assetNotFound: return "asset_not_found"
        case .noImage: return "image_unavailable"
        case .encode: return "encode_failed"
        case .noResource: return "resource_unavailable"
        case .hashMismatch: return "sha256_mismatch"
        case .importFailed(let m): return "import_failed: \(m)"
        case .unconfirmed: return "asset_not_confirmed"
        }
    }
}

public final class MediaWorker: @unchecked Sendable {
    public static let importAlbum = "CloudBridge Imports"
    let workDir: URL

    public init() throws {
        // One scratch directory per connector instance (the default instance keeps its historical name).
        let suffix = ConnectorInstance.name.map { "-\($0)" } ?? ""
        let base = FileManager.default.temporaryDirectory.appendingPathComponent("cloudbridge-\(getuid())\(suffix)", isDirectory: true)
        try FileManager.default.createDirectory(at: base, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        try FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: base.path)
        workDir = base
    }

    func asset(_ local: String) -> PHAsset? {
        // PRIVACY: nil options would return hidden assets. Never serve a hidden asset through ordinary paths.
        PHAsset.fetchAssets(withLocalIdentifiers: [local], options: LibraryIndexer.visibleOnly()).firstObject.flatMap { $0.isHidden ? nil : $0 }
    }

    /// Fresh visibility re-check used right before any upload (an asset may be hidden while its bytes are produced).
    public func stillVisible(_ local: String) -> Bool { asset(local) != nil }

    // MARK: Images

    /// Downscaled image for an asset, at most `maxPixel` on the longest side, with EXIF orientation applied.
    ///
    /// Finding (2026-11-26, macOS 27.2): `PHImageManager.requestImage` (NSImage) returns nil with no error for every
    /// delivery/resize mode, while `requestImageDataAndOrientation` works. So images are decoded from the data API with
    /// ImageIO (which uses the embedded thumbnail when large enough), and video frames come from AVFoundation.
    func image(_ asset: PHAsset, maxPixel: Int, timeout: TimeInterval = 120,
               version: PHImageRequestOptionsVersion = .current) async -> CGImage? {
        if asset.mediaType == .video {
            return await videoFrame(asset, maxPixel: maxPixel, timeout: timeout,
                                    version: version == .current ? .current : .original)
        }
        guard let data = await imageData(asset, version: version, timeout: timeout),
              let src = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: false,
            kCGImageSourceCreateThumbnailFromImageIfAbsent: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixel,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        if let t = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary),
           max(t.width, t.height) >= min(maxPixel, max(asset.pixelWidth, asset.pixelHeight)) * 3 / 4 {
            return t
        }
        // The embedded thumbnail is too small for this size: decode from the full image.
        var always = opts
        always[kCGImageSourceCreateThumbnailFromImageAlways] = true
        return CGImageSourceCreateThumbnailAtIndex(src, 0, always as CFDictionary)
    }

    /// Full image data of an asset in the given version (`.current` = edited, `.unadjusted` = the original without
    /// edits), downloading from iCloud if needed. The same request the thumbnail and preview paths make.
    func imageData(_ asset: PHAsset, version: PHImageRequestOptionsVersion, timeout: TimeInterval = 120) async -> Data? {
        await withCheckedContinuation { (cont: CheckedContinuation<Data?, Never>) in
            let once = ResumeOnce(cont)
            let o = PHImageRequestOptions()
            o.deliveryMode = .highQualityFormat
            o.version = version
            o.isNetworkAccessAllowed = true
            let id = PHImageManager.default().requestImageDataAndOrientation(for: asset, options: o) { d, _, _, info in
                if (info?[PHImageCancelledKey] as? Bool) == true || info?[PHImageErrorKey] != nil { once.resume(nil); return }
                once.resume(d)
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                if once.resume(nil) { PHImageManager.default().cancelImageRequest(id) }
            }
        }
    }

    func videoFrame(_ asset: PHAsset, maxPixel: Int, timeout: TimeInterval,
                    version: PHVideoRequestOptionsVersion = .current) async -> CGImage? {
        let av: AVAsset? = await withCheckedContinuation { (cont: CheckedContinuation<AVAsset?, Never>) in
            let once = ResumeOnce(cont)
            let o = PHVideoRequestOptions()
            o.isNetworkAccessAllowed = true
            o.deliveryMode = .fastFormat
            o.version = version
            let id = PHImageManager.default().requestAVAsset(forVideo: asset, options: o) { a, _, info in
                if info?[PHImageErrorKey] != nil { once.resume(nil); return }
                once.resume(a)
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                if once.resume(nil) { PHImageManager.default().cancelImageRequest(id) }
            }
        }
        guard let av else { return nil }
        let gen = AVAssetImageGenerator(asset: av)
        gen.appliesPreferredTrackTransform = true
        gen.maximumSize = CGSize(width: maxPixel, height: maxPixel)
        let at = CMTime(seconds: min(1, max(0, asset.duration / 2)), preferredTimescale: 600)
        return try? await gen.image(at: at).image
    }

    static func jpeg(_ image: CGImage, quality: Double) throws -> Data {
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else { throw MediaError.encode }
        // No metadata is copied: thumbnails and previews carry no EXIF/GPS.
        CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { throw MediaError.encode }
        return out as Data
    }

    /// Diagnostic: runs the real thumbnail path and reports size and timing only (no identifiers, no pixels).
    public func diagnoseImage(local: String, size: CGFloat) async -> String {
        let t0 = Date()
        do {
            let jpeg = try await thumbnail(local: local)
            let dims = CGImageSourceCreateWithData(jpeg as CFData, nil)
                .flatMap { CGImageSourceCopyPropertiesAtIndex($0, 0, nil) as? [CFString: Any] }
                .map { "\($0[kCGImagePropertyPixelWidth] ?? "?")x\($0[kCGImagePropertyPixelHeight] ?? "?")" } ?? "?"
            return "ok bytes=\(jpeg.count) dims=\(dims) ms=\(Int(Date().timeIntervalSince(t0) * 1000))"
        } catch { return "failed \(error)" }
    }

    /// Thumbnail/preview for an already-resolved asset (used by the Private gallery; the asset may be hidden).
    public func jpeg(for asset: PHAsset, maxPixel: Int, quality: Double) async throws -> Data {
        guard let img = await image(asset, maxPixel: maxPixel) else { throw MediaError.noImage }
        return try Self.jpeg(img, quality: quality)
    }

    public func thumbnail(local: String) async throws -> Data {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        // 384 px on the longest side keeps the short side ≥ 256 px for 3:2 photos (sharp on the unfolded Fold grid).
        guard let img = await image(a, maxPixel: 384) else { throw MediaError.noImage }
        return try Self.jpeg(img, quality: 0.72)
    }

    public func preview(local: String) async throws -> Data {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        guard let img = await image(a, maxPixel: 1600) else { throw MediaError.noImage }
        return try Self.jpeg(img, quality: 0.85)
    }

    // MARK: Originals

    public struct OriginalFile { public let url: URL; public let mime: String; public let filename: String; public let sha256: String }

    /// Writes the asset's original primary resource to a private temp file, downloading from iCloud if needed.
    public func original(local: String) async throws -> OriginalFile {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        return try await resourceFile(a, preferring: Self.originalTypes(a))
    }

    // Resource preferences (PHAssetResourceType, documented). `.photo`/`.video`/`.pairedVideo` are the originals as
    // captured; the `fullSize*` types exist only for edited assets and hold the current (edited) render.
    static func originalTypes(_ a: PHAsset) -> [PHAssetResourceType] {
        a.mediaType == .video ? [.video, .fullSizeVideo] : [.photo, .fullSizePhoto]
    }
    static func currentTypes(_ a: PHAsset) -> [PHAssetResourceType] {
        a.mediaType == .video ? [.fullSizeVideo, .video] : [.fullSizePhoto, .photo]
    }
    static func liveTypes(current: Bool) -> [PHAssetResourceType] {
        current ? [.fullSizePairedVideo, .pairedVideo] : [.pairedVideo]
    }

    /// Writes the first available resource of `types` to a private temp file (downloading from iCloud if needed).
    func resourceFile(_ a: PHAsset, preferring types: [PHAssetResourceType]) async throws -> OriginalFile {
        let resources = PHAssetResource.assetResources(for: a)
        guard let res = types.lazy.compactMap({ t in resources.first { $0.type == t } }).first else { throw MediaError.noResource }
        let dest = workDir.appendingPathComponent(UUID().uuidString)
        let o = PHAssetResourceRequestOptions()
        o.isNetworkAccessAllowed = true
        do {
            try await PHAssetResourceManager.default().writeData(for: res, toFile: dest, options: o)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
            let mime = UTType(res.uniformTypeIdentifier)?.preferredMIMEType ?? "application/octet-stream"
            return OriginalFile(url: dest, mime: mime, filename: res.originalFilename, sha256: try Self.sha256(file: dest))
        } catch {
            discard(dest)
            throw error
        }
    }

    // MARK: Track 2: versions and Live Photos (docs/api-reference.md §3a)

    /// The full-size current (edited) file; for an unedited asset, the original file.
    public func currentOriginal(local: String) async throws -> OriginalFile {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        return try await resourceFile(a, preferring: Self.currentTypes(a))
    }

    /// A ≈1600 px JPEG of the unedited original (the counterpart of `preview`, which renders the current version).
    public func previewOriginal(local: String) async throws -> Data {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        guard let img = await image(a, maxPixel: 1600, version: .unadjusted) else { throw MediaError.noImage }
        return try Self.jpeg(img, quality: 0.85)
    }

    /// The paired video of a Live Photo (`.pairedVideo`, through PHAssetResourceManager); `current` prefers the edited
    /// `.fullSizePairedVideo`.
    public func liveVideo(local: String, current: Bool) async throws -> OriginalFile {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        guard a.mediaSubtypes.contains(.photoLive) else { throw MediaError.noResource }
        return try await resourceFile(a, preferring: Self.liveTypes(current: current))
    }

    /// EXIF and file facts for an image, from the unedited original's data: the same data request the thumbnail
    /// path makes, so the camera's EXIF is read rather than an edited render's. The size is that data's length.
    public func detail(local: String) async throws -> (PHAsset, AssetDetail.Info) {
        guard let a = asset(local) else { throw MediaError.assetNotFound }
        let facts = AssetDetail.fileFacts(a)
        guard a.mediaType == .image else {
            return (a, AssetDetail.Info(exif: nil, fileSize: nil, filename: facts.filename, uti: facts.uti))
        }
        guard let data = await imageData(a, version: .unadjusted) else { throw MediaError.noImage }
        return (a, AssetDetail.Info(exif: AssetDetail.exif(from: data), fileSize: Int64(data.count),
                                    filename: facts.filename, uti: facts.uti))
    }

    /// Writes data to a private temp file (for task content uploads); the caller discards it.
    public func temporaryFile(_ data: Data) throws -> (URL, String) {
        let dest = workDir.appendingPathComponent(UUID().uuidString)
        guard FileManager.default.createFile(atPath: dest.path, contents: data, attributes: [.posixPermissions: 0o600]) else {
            throw MediaError.encode
        }
        return (dest, SHA256Hex.of(data))
    }

    public static func sha256(file: URL) throws -> String {
        let h = try FileHandle(forReadingFrom: file)
        defer { try? h.close() }
        var hasher = SHA256()
        while let chunk = try h.read(upToCount: 4 << 20), !chunk.isEmpty { hasher.update(data: chunk) }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    // MARK: Import (PHAssetCreationRequest only; never edits or deletes existing assets)

    /// Imports `file` into Apple Photos and the "CloudBridge Imports" album (`importAlbum`), unless the ledger shows that this SHA-256 was
    /// already imported and the asset still exists. Returns the confirmed localIdentifier.
    public func importFile(_ file: URL, sha256 expected: String?, isVideo: Bool, filename: String?, ledger: ImportLedger) async throws -> String {
        let actual = try Self.sha256(file: file)
        if let expected, expected.lowercased() != actual { throw MediaError.hashMismatch }
        if let existing = await ledger.local(for: actual), asset(existing) != nil { return existing }

        var placeholder: String?
        do {
            try await PHPhotoLibrary.shared().performChanges {
                let req = PHAssetCreationRequest.forAsset()
                let opts = PHAssetResourceCreationOptions()
                opts.shouldMoveFile = false
                if let filename { opts.originalFilename = filename }
                req.addResource(with: isVideo ? .video : .photo, fileURL: file, options: opts)
                guard let p = req.placeholderForCreatedAsset else { return }
                placeholder = p.localIdentifier
                let albums = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .albumRegular,
                                                                     options: PhotoLibraryProbe.titleOptions(Self.importAlbum))
                if let album = albums.firstObject {
                    PHAssetCollectionChangeRequest(for: album)?.addAssets([p] as NSArray)
                } else {
                    PHAssetCollectionChangeRequest.creationRequestForAssetCollection(withTitle: Self.importAlbum).addAssets([p] as NSArray)
                }
            }
        } catch {
            throw MediaError.importFailed(String(describing: error))
        }
        guard let local = placeholder, asset(local) != nil else { throw MediaError.unconfirmed }
        try await ledger.record(sha: actual, local: local)
        return local
    }

    public func discard(_ url: URL) { try? FileManager.default.removeItem(at: url) }
}
