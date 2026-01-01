// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos
import AVFoundation
import ImageIO

/// One answer to a `private.original` job: the bytes of the requested range (empty iff the range starts at or past
/// the end) and the total size of the resource.
public struct PrivateChunk: Equatable {
    public let data: Data
    public let contentType: String
    public let total: Int64

    /// Pure slicing of an in-memory resource (images).
    public static func of(_ whole: Data, contentType: String, start: Int64, length: Int) throws -> PrivateChunk {
        let total = Int64(whole.count)
        guard let r = try PrivateRequest.slice(total: total, start: start, length: length) else {
            return PrivateChunk(data: Data(), contentType: contentType, total: total)
        }
        let lo = whole.startIndex + Int(r.lowerBound), hi = whole.startIndex + Int(r.upperBound)
        return PrivateChunk(data: whole.subdata(in: lo..<hi), contentType: contentType, total: total)
    }
}

/// Full-resolution reads for the Private gallery. Read-only PhotoKit requests; nothing is written to disk: images are
/// held in memory, videos are read in place from the file PhotoKit hands out (`AVURLAsset.url`).
///
/// Version semantics (deliberate): images are served at `.current` (the photo as it looks in Apple Photos, edits
/// included), videos at `.original` (the file as captured). An edited video's current version may be an
/// AVComposition with no single file to range-read, so videos never use `.current`. A file that changes size between
/// chunks (e.g. iCloud finished a download) shows up as a different `X-Private-Total`; detecting that is the phone's job.
enum PrivateMedia {
    /// The full-size current rendition. JPEG/HEIC/HEIF/PNG are passed through; anything else (RAW, TIFF, GIF…) is
    /// rendered at full size, orientation applied, and encoded as JPEG in memory.
    static func fullImage(_ asset: PHAsset, timeout: TimeInterval = 120) async throws -> (data: Data, contentType: String) {
        let got: (Data, String?)? = await withCheckedContinuation { (cont: CheckedContinuation<(Data, String?)?, Never>) in
            let once = ResumeOnce(cont)
            let o = PHImageRequestOptions()
            o.deliveryMode = .highQualityFormat
            o.version = .current
            o.isNetworkAccessAllowed = true
            let id = PHImageManager.default().requestImageDataAndOrientation(for: asset, options: o) { d, uti, _, info in
                if (info?[PHImageCancelledKey] as? Bool) == true || info?[PHImageErrorKey] != nil { once.resume(nil); return }
                once.resume(d.map { ($0, uti) })
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                if once.resume(nil) { PHImageManager.default().cancelImageRequest(id) }
            }
        }
        guard let (data, uti) = got else { throw PrivateError.unavailable }
        if let ct = PrivateRequest.imageContentType(uti: uti) { return (data, ct) }
        guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { throw PrivateError.encode }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: max(asset.pixelWidth, asset.pixelHeight, 1),
            kCGImageSourceCreateThumbnailWithTransform: true,
        ]
        guard let img = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { throw PrivateError.encode }
        return (try MediaWorker.jpeg(img, quality: 0.92), "image/jpeg")
    }

    /// A byte range of the original video file, read in place (no copy). Fails `video_unsupported` when PhotoKit
    /// does not hand out a file-backed asset (e.g. a composition).
    static func videoChunk(_ asset: PHAsset, start: Int64, length: Int, timeout: TimeInterval = 120) async throws -> PrivateChunk {
        let av: AVAsset? = await withCheckedContinuation { (cont: CheckedContinuation<AVAsset?, Never>) in
            let once = ResumeOnce(cont)
            let o = PHVideoRequestOptions()
            o.isNetworkAccessAllowed = true
            o.deliveryMode = .highQualityFormat
            o.version = .original
            let id = PHImageManager.default().requestAVAsset(forVideo: asset, options: o) { a, _, info in
                if info?[PHImageErrorKey] != nil { once.resume(nil); return }
                once.resume(a)
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                if once.resume(nil) { PHImageManager.default().cancelImageRequest(id) }
            }
        }
        guard let av else { throw PrivateError.unavailable }
        guard let url = (av as? AVURLAsset)?.url, url.isFileURL,
              let ct = PrivateRequest.videoContentType(pathExtension: url.pathExtension) else {
            throw PrivateError.videoUnsupported
        }
        return try readChunk(url, contentType: ct, start: start, length: length)
    }

    /// Reads `[start, start+length)` of a file in place (pure file I/O, unit tested with a synthetic temp file).
    static func readChunk(_ url: URL, contentType: String, start: Int64, length: Int) throws -> PrivateChunk {
        guard let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize else { throw PrivateError.readFailed }
        let total = Int64(size)
        guard let r = try PrivateRequest.slice(total: total, start: start, length: length) else {
            return PrivateChunk(data: Data(), contentType: contentType, total: total)
        }
        do {
            let fh = try FileHandle(forReadingFrom: url)
            defer { try? fh.close() }
            try fh.seek(toOffset: UInt64(r.lowerBound))
            let want = Int(r.upperBound - r.lowerBound)
            var out = Data(capacity: want)
            while out.count < want, let d = try fh.read(upToCount: want - out.count), !d.isEmpty { out.append(d) }
            guard out.count == want else { throw PrivateError.readFailed }
            return PrivateChunk(data: out, contentType: contentType, total: total)
        } catch let e as PrivateError { throw e } catch { throw PrivateError.readFailed }
    }
}
