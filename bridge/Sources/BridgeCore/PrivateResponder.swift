// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos

/// Media reads for resolved hidden assets. PhotoKit in production, a fake in tests.
public protocol PrivateMediaSource: Sendable {
    func jpeg(local: String, maxPixel: Int, quality: Double) async throws -> Data
    func isVideo(local: String) -> Bool
    func fullImage(local: String) async throws -> (data: Data, contentType: String)
    func videoChunk(local: String, start: Int64, length: Int) async throws -> PrivateChunk
}

/// The body the connector PUTs to `/connector/private/{job_id}/content`.
public struct PrivateAnswer: Equatable {
    public let data: Data
    public let contentType: String
    public let headers: [String: String]
}

/// Answers one validated private job (docs/api-reference.md §5a v2) within an effective scope. Pure orchestration over
/// `PrivateGallery` and a `PrivateMediaSource`: no PhotoKit writes, no disk, no logging of ids.
public struct PrivateResponder: Sendable {
    let gallery: PrivateGallery
    let media: PrivateMediaSource
    /// Re-read right before anything leaves the Mac: the owner may switch the scope off mid-request.
    let localScope: @Sendable () -> PrivateScope

    public init(gallery: PrivateGallery, media: PrivateMediaSource, localScope: @escaping @Sendable () -> PrivateScope) {
        self.gallery = gallery; self.media = media; self.localScope = localScope
    }

    func resolve(_ id: String, _ scope: PrivateScope) async throws -> String {
        guard let local = await gallery.resolve(id, scope: scope) else { throw PrivateError.notFound }
        return local
    }

    /// Fails closed when the local switch went off (or stricter) while the media was being read.
    func recheck(_ scope: PrivateScope, id: String? = nil) async throws {
        let now = localScope()
        guard now != .off else { await gallery.clear(); throw PrivateError.disabledOnMac }
        guard scope <= now else { throw PrivateError.scopeOff }
        if let id { _ = try await resolve(id, scope) }   // still hidden and still in scope
    }

    /// Any failure drops the cached full-size image (review M3): nothing private outlives a failed job.
    public func answer(_ request: PrivateRequest, hubScope: String?) async throws -> PrivateAnswer {
        do { return try await respond(request, hubScope: hubScope) }
        catch { await gallery.dropImage(); throw error }
    }

    func respond(_ request: PrivateRequest, hubScope: String?) async throws -> PrivateAnswer {
        let local = localScope()
        guard local != .off else { await gallery.clear(); throw PrivateError.disabledOnMac }
        let scope = PrivateScope.effective(hub: hubScope, local: local)
        guard scope != .off else { await gallery.clear(); throw PrivateError.scopeOff }
        switch request {
        case .list(let offset, let limit):
            let page = await gallery.list(offset: offset, limit: limit, scope: scope)
            let body = try JSONEncoder.hub.encode(page)
            try await recheck(scope)
            return PrivateAnswer(data: body, contentType: "application/json", headers: [:])
        case .thumb(let id), .preview(let id):
            let isThumb: Bool
            if case .thumb = request { isThumb = true } else { isThumb = false }
            let l = try await resolve(id, scope)
            let jpeg = try await media.jpeg(local: l, maxPixel: isThumb ? 384 : 1600, quality: isThumb ? 0.72 : 0.85)
            try await recheck(scope, id: id)
            return PrivateAnswer(data: jpeg, contentType: "image/jpeg", headers: [:])
        case .original(let id, let start, let length):
            let l = try await resolve(id, scope)
            let chunk: PrivateChunk
            if media.isVideo(local: l) {
                chunk = try await media.videoChunk(local: l, start: start, length: length)
            } else if let cached = await gallery.cachedImage(id) {
                chunk = try PrivateChunk.of(cached.data, contentType: cached.contentType, start: start, length: length)
            } else {
                let full = try await media.fullImage(local: l)
                await gallery.storeImage(id, data: full.data, contentType: full.contentType)
                chunk = try PrivateChunk.of(full.data, contentType: full.contentType, start: start, length: length)
            }
            try await recheck(scope, id: id)
            return PrivateAnswer(data: chunk.data, contentType: chunk.contentType,
                                 headers: ["X-Private-Total": String(chunk.total)])
        }
    }
}

/// Production media source over PhotoKit (read-only requests only).
public struct PhotoKitPrivateMedia: PrivateMediaSource {
    let worker: MediaWorker
    public init(worker: MediaWorker) { self.worker = worker }

    func asset(_ local: String) throws -> PHAsset {
        guard let a = PhotoKitHiddenLibrary.asset(local: local), a.isHidden else { throw PrivateError.notFound }
        return a
    }

    public func jpeg(local: String, maxPixel: Int, quality: Double) async throws -> Data {
        try await worker.jpeg(for: try asset(local), maxPixel: maxPixel, quality: quality)
    }

    public func isVideo(local: String) -> Bool { PhotoKitHiddenLibrary.asset(local: local)?.mediaType == .video }

    public func fullImage(local: String) async throws -> (data: Data, contentType: String) {
        try await PrivateMedia.fullImage(try asset(local))
    }

    public func videoChunk(local: String, start: Int64, length: Int) async throws -> PrivateChunk {
        try await PrivateMedia.videoChunk(try asset(local), start: start, length: length)
    }
}
