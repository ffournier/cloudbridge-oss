// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import ImageIO
import Photos

/// Asset detail for the info panel (docs/api-reference.md §3a): EXIF read with ImageIO from the image data
/// MediaWorker fetches, plus file facts from PHAssetResource. Values are clamped to what the hub accepts, so one odd
/// file can never make the hub refuse a whole index batch. Nothing here is logged.
public enum AssetDetail {
    public static let maxText = 200

    public struct Info: Equatable {
        public var exif: ExifRecord?
        public var fileSize: Int64?
        public var filename: String?
        public var uti: String?
    }

    /// EXIF of the first image in `data`, or nil when it carries none of the fields we show.
    public static func exif(from data: Data) -> ExifRecord? {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any] else { return nil }
        let e = exif(properties: props)
        return e.isEmpty ? nil : e
    }

    static func exif(properties props: [CFString: Any]) -> ExifRecord {
        let tiff = props[kCGImagePropertyTIFFDictionary] as? [CFString: Any] ?? [:]
        let ex = props[kCGImagePropertyExifDictionary] as? [CFString: Any] ?? [:]
        var r = ExifRecord()
        r.make = text(tiff[kCGImagePropertyTIFFMake])
        r.model = text(tiff[kCGImagePropertyTIFFModel])
        r.lens = text(ex[kCGImagePropertyExifLensModel])
        if let isos = ex[kCGImagePropertyExifISOSpeedRatings] as? [Any], let first = isos.first { r.iso = positive(first) }
        r.exposure = positive(ex[kCGImagePropertyExifExposureTime])
        r.aperture = positive(ex[kCGImagePropertyExifFNumber])
        r.focalLength = positive(ex[kCGImagePropertyExifFocalLength])
        r.focalLength35mm = positive(ex[kCGImagePropertyExifFocalLenIn35mmFilm])
        if let b = number(ex[kCGImagePropertyExifExposureBiasValue]), (-100...100).contains(b) { r.exposureBias = b }
        if let f = ex[kCGImagePropertyExifFlash] as? NSNumber { r.flash = (f.intValue & 1) == 1 }  // bit 0: flash fired
        return r
    }

    static func text(_ v: Any?) -> String? {
        guard let s = v as? String else { return nil }
        let t = s.trimmingCharacters(in: .whitespacesAndNewlines.union(.controlCharacters))
        return t.isEmpty ? nil : String(t.prefix(maxText))
    }

    static func number(_ v: Any?) -> Double? {
        guard let n = v as? NSNumber else { return nil }
        let d = n.doubleValue
        return d.isFinite ? d : nil
    }

    static func positive(_ v: Any?) -> Double? {
        guard let d = number(v), d >= 0, d <= 9_007_199_254_740_992 else { return nil }
        return d
    }

    /// Original filename and UTI of the asset's primary resource (no download: PHAssetResource is local metadata).
    static func fileFacts(_ asset: PHAsset) -> (filename: String?, uti: String?) {
        let resources = PHAssetResource.assetResources(for: asset)
        let wanted: [PHAssetResourceType] = asset.mediaType == .video ? [.video, .fullSizeVideo] : [.photo, .fullSizePhoto]
        guard let res = wanted.lazy.compactMap({ t in resources.first { $0.type == t } }).first else { return (nil, nil) }
        let name = res.originalFilename.isEmpty ? nil : String(res.originalFilename.prefix(512))
        let uti = res.uniformTypeIdentifier.isEmpty ? nil : String(res.uniformTypeIdentifier.prefix(maxText))
        return (name, uti)
    }

    // MARK: PhotoKit enum names for the v5 index fields (docs/api-reference.md §5)

    static func playbackStyle(_ s: PHAsset.PlaybackStyle) -> String? {
        switch s {
        case .image: return "image"
        case .imageAnimated: return "image_animated"
        case .livePhoto: return "live_photo"
        case .video: return "video"
        case .videoLooping: return "video_looping"
        default: return nil
        }
    }

    static func sourceType(_ s: PHAssetSourceType) -> String? {
        if s.contains(.typeUserLibrary) { return "user_library" }
        if s.contains(.typeCloudShared) { return "cloud_shared" }
        if s.contains(.typeiTunesSynced) { return "itunes_synced" }
        return nil
    }

    /// PhotoKit's adjustment format identifier, if it has the shape the hub accepts (else not sent).
    static func adjustmentFormat(_ s: String?) -> String? {
        guard let s, s.range(of: "^[A-Za-z0-9_.:-]{1,128}$", options: .regularExpression) != nil else { return nil }
        return s
    }

    /// Opaque burst id: a PhotoKit burst identifier never leaves the Mac (docs/api-reference.md §5: "never a PhotoKit identifier").
    static func burstID(_ s: String?) -> String? {
        guard let s, !s.isEmpty else { return nil }
        return AssetID.make(s, namespace: "burst:")
    }
}
