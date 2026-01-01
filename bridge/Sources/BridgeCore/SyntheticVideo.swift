// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import AVFoundation
import CoreGraphics
import CoreText
import CoreVideo

/// Generates a short synthetic H.264 QuickTime video from drawn frames, so that no real recording is ever used in
/// tests (Private gallery video validation). The caller owns and deletes the output file.
public enum SyntheticVideo {
    public enum Failure: Error { case writer, buffer }

    public static func writeMOV(to url: URL, label: String, width: Int = 640, height: Int = 480,
                                fps: Int32 = 10, seconds: Int = 3) async throws {
        try? FileManager.default.removeItem(at: url)
        let writer = try AVAssetWriter(outputURL: url, fileType: .mov)
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
            AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: width, AVVideoHeightKey: height,
        ])
        input.expectsMediaDataInRealTime = false
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32ARGB,
            kCVPixelBufferWidthKey as String: width, kCVPixelBufferHeightKey as String: height,
        ])
        guard writer.canAdd(input) else { throw Failure.writer }
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? Failure.writer }
        writer.startSession(atSourceTime: .zero)
        let frames = Int(fps) * seconds
        for i in 0..<frames {
            while !input.isReadyForMoreMediaData { try await Task.sleep(nanoseconds: 2_000_000) }
            guard let pool = adaptor.pixelBufferPool else { throw Failure.buffer }
            var buf: CVPixelBuffer?
            CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buf)
            guard let pb = buf else { throw Failure.buffer }
            try draw(pb, frame: i, of: frames, label: label, width: width, height: height)
            guard adaptor.append(pb, withPresentationTime: CMTime(value: CMTimeValue(i), timescale: fps)) else {
                throw writer.error ?? Failure.writer
            }
        }
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? Failure.writer }
    }

    static func draw(_ pb: CVPixelBuffer, frame: Int, of total: Int, label: String, width: Int, height: Int) throws {
        CVPixelBufferLockBaseAddress(pb, [])
        defer { CVPixelBufferUnlockBaseAddress(pb, []) }
        guard let ctx = CGContext(data: CVPixelBufferGetBaseAddress(pb), width: width, height: height, bitsPerComponent: 8,
                                  bytesPerRow: CVPixelBufferGetBytesPerRow(pb), space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipFirst.rawValue) else { throw Failure.buffer }
        let t = CGFloat(frame) / CGFloat(max(1, total - 1))
        ctx.setFillColor(CGColor(srgbRed: 0.1 + 0.5 * t, green: 0.2, blue: 0.6 - 0.4 * t, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
        // A moving bar makes playback and seeking visibly verifiable.
        ctx.setFillColor(CGColor(gray: 1, alpha: 1))
        ctx.fill(CGRect(x: CGFloat(width - 40) * t, y: 40, width: 40, height: 40))
        let font = CTFontCreateWithName("Helvetica-Bold" as CFString, 28, nil)
        let attrs: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): font,
            NSAttributedString.Key(kCTForegroundColorAttributeName as String): CGColor(gray: 1, alpha: 1),
        ]
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: "\(label) \(frame + 1)/\(total)", attributes: attrs))
        ctx.textPosition = CGPoint(x: 30, y: CGFloat(height) / 2)
        CTLineDraw(line, ctx)
    }
}
