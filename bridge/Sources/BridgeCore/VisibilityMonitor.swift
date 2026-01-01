// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos

/// Keeps the hub's hidden-asset tombstones in step with Apple Photos (docs/api-reference.md §5b).
///
/// - Authoritative sweep: the full hidden set (ordinary-namespace ids), chunked; the hub's final-chunk handling
///   sets `verified_at`. Run at startup and every 10 minutes.
/// - Delta: a PHPhotoLibraryChangeObserver triggers a recompute (2 s quiet, at most 5 s after the first change) and
///   sends additions/removals immediately.
///
/// Actors are reentrant across `await`, so isolation alone does NOT serialize snapshot → publish → baseline. Every
/// sweep and delta therefore runs on an explicit task chain (`serialized`): an operation starts only after the
/// previous one has fully finished, so a delta can never publish a snapshot older than the last published baseline
/// (no stale `hidden_remove`). Only opaque ids and counts leave the Mac.
public actor VisibilityEngine {
    private let hub: HubClient
    private let log: (String) -> Void
    private var known: Set<String>?                 // last hidden set successfully published
    private var supportsAPI = true
    private var lastProbe = Date.distantPast
    private var tail: Task<Void, Never>?            // end of the serialization chain
    private var pendingShrinkSet: Set<String>?      // shrunken hidden set awaiting an identical confirming snapshot
    private var pendingShrinkAt: TimeInterval?      // monotonic system uptime of the first observation
    private var pendingShrinkObservations = 0
    static let shrinkConfirmDelay: TimeInterval = 60
    private var confirmedShrink = false             // current snapshot is a twice-confirmed large shrink

    /// Runs `op` strictly after every previously submitted operation has completed.
    private func serialized<T: Sendable>(_ op: @escaping @Sendable () async -> T) async -> T {
        let previous = tail
        let task = Task<T, Never> { _ = await previous?.value; return await op() }
        tail = Task { _ = await task.value }
        return await task.value
    }
    static let reprobeInterval: TimeInterval = 3600
    static let initialChunk = 5000, minChunk = 250

    public init(hub: HubClient, log: @escaping (String) -> Void) { self.hub = hub; self.log = log }

    /// `generation` = snapshot time in ms since epoch, taken before the hidden set is read, so the hub can reject an
    /// un-hide that is older than the hide it would override (docs/api-reference.md §5b "Ordering").
    struct SweepChunk: Encodable {
        let sweepId: String; let seq: Int; let hiddenIds: [String]; let final: Bool; let generation: Int64
        /// Set only after a >50% shrink of the hidden set was confirmed by two consecutive snapshots.
        let allowShrink: Bool
    }
    struct Delta: Encodable { let hiddenAdd: [String]; let hiddenRemove: [String]; let generation: Int64 }
    /// Monotonic generation: max(wall-clock ms, last + 1), persisted, so a clock step back can never produce a
    /// generation older than one already sent (which would wedge sweeps with 409 stale_sweep).
    static func generationNow() -> Int64 {
        let url = ConnectorStore.directory.appendingPathComponent("visibility-generation")
        let last = (try? String(contentsOf: url, encoding: .utf8)).flatMap { Int64($0.trimmingCharacters(in: .whitespacesAndNewlines)) } ?? 0
        let g = max(Int64(Date().timeIntervalSince1970 * 1000), last + 1)
        try? ConnectorStore.writePrivate(Data(String(g).utf8), to: url)
        return g
    }

    public enum SweepRefusal: Error { case notAuthorized, libraryUnavailable, inconsistentCounts, suspiciousShrink }

    /// Hidden set, but only if the library is verifiably usable and self-consistent; otherwise refuse to attest.
    /// Counts check: visible + hidden must equal the total with hidden included (catches a predicate miss).
    private func verifiedHiddenSet() throws -> Set<String> {
        guard PHPhotoLibrary.authorizationStatus(for: .readWrite) == .authorized else { throw SweepRefusal.notAuthorized }
        let all = PHFetchOptions(); all.includeHiddenAssets = true
        let total = PHAsset.fetchAssets(with: all).count
        let visible = PHAsset.fetchAssets(with: LibraryIndexer.visibleOnly()).count
        guard total > 0, visible > 0 else { throw SweepRefusal.libraryUnavailable }
        let hidden = Set(LibraryIndexer.hiddenOrdinaryIDs())
        guard visible + hidden.count == total else { throw SweepRefusal.inconsistentCounts }
        // A hidden set shrinking by more than half must be confirmed by two consecutive snapshots.
        confirmedShrink = false
        // Same threshold as the hub (API §5b): un-hiding > 100 ids or > 20% of the known hidden set needs a
        // confirmed snapshot (then `allow_shrink`). Smaller un-hides normally arrive as deltas.
        if let k = known, case let removed = k.subtracting(hidden).count, removed > 100 || (removed > 0 && removed * 5 > k.count) {
            // Confirmation needs the IDENTICAL hidden set from a snapshot taken at least 60 s earlier.
            // Monotonic uptime (cannot be stepped) + at least two further identical observations.
            let nowUp = ProcessInfo.processInfo.systemUptime
            if pendingShrinkSet == hidden { pendingShrinkObservations += 1 }
            else { pendingShrinkSet = hidden; pendingShrinkAt = nowUp; pendingShrinkObservations = 0 }
            guard let at = pendingShrinkAt, nowUp - at >= Self.shrinkConfirmDelay, pendingShrinkObservations >= 2 else {
                throw SweepRefusal.suspiciousShrink
            }
            confirmedShrink = true
        }
        pendingShrinkSet = nil; pendingShrinkAt = nil; pendingShrinkObservations = 0
        return hidden
    }
    struct SweepReply: Decodable { let tombstones: Int?; let verifiedAt: String? }

    static func routeMissing(_ code: Int) -> Bool { code == 404 || code == 405 }

    /// Called when the hub proves it speaks §5b (its heartbeat carries `sweep_required`): stop using the fallback now.
    public func hubAdvertisesVisibility() { if !supportsAPI { supportsAPI = true; log("hub advertises visibility API; switching from fallback") } }

    private func maybeReprobe() {
        if !supportsAPI && Date().timeIntervalSince(lastProbe) >= Self.reprobeInterval { supportsAPI = true }
    }

    /// Authoritative full sweep (serialized with deltas). Throws only if neither the §5b sweep nor the fallback
    /// completes; a 413 that survives chunk halving fails closed into the deletion fallback.
    public func sweep() async throws {
        let r: Result<Void, Error> = await serialized { [self] in
            do { try await self.sweepNow(); return .success(()) } catch { return .failure(error) }
        }
        try r.get()
    }

    private func sweepNow() async throws {
        maybeReprobe()
        var generation = Self.generationNow()
        var hidden = try verifiedHiddenSet()
        if supportsAPI {
            var attempt = 0
            while true {
                do {
                    try await publishSweep(Array(hidden), generation: generation)
                    known = hidden
                    return
                } catch HubError.http(409, let body) where body.contains("stale_sweep") && attempt < 3 {
                    // The hub already applied a newer sweep: take a fresh snapshot (newer generation) and retry.
                    attempt += 1
                    generation = Self.generationNow()
                    hidden = try verifiedHiddenSet()
                } catch HubError.http(let code, _) where Self.routeMissing(code) || code == 413 {
                    if Self.routeMissing(code) { supportsAPI = false; lastProbe = Date() }
                    log("visibility API unavailable (HTTP \(code)); deletion fallback")
                    break
                }
            }
        }
        let ids = Array(hidden)
        try await deleteFallback(ids)
        known = hidden
        log("hidden sweep (fallback): \(ids.count) hidden ids enforced absent on hub")
    }

    /// Sends one sweep, halving the chunk size on 413 (the old hub answers 413 before routing; a smaller body then
    /// yields 404, which switches to the fallback).
    private func publishSweep(_ ids: [String], generation: Int64) async throws {
        var chunk = Self.initialChunk
        while true {
            let sweepID = (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
            do {
                var seq = 0, i = 0
                repeat {
                    let part = Array(ids[min(i, ids.count)..<min(i + chunk, ids.count)])
                    i += chunk
                    let final = i >= ids.count
                    let r = try await hub.json(SweepReply.self, "api/v1/connector/visibility/sweep", method: "POST",
                                               body: SweepChunk(sweepId: sweepID, seq: seq, hiddenIds: part, final: final,
                                                                generation: generation, allowShrink: final && confirmedShrink))
                    if final { log("visibility sweep: \(ids.count) hidden ids, tombstones=\(r.tombstones ?? -1), verified") }
                    seq += 1
                } while i < ids.count
                return
            } catch HubError.http(413, _) where chunk > Self.minChunk {
                chunk /= 2                         // retry the whole sweep with a fresh sweep_id
            }
        }
    }

    private func deleteFallback(_ ids: [String]) async throws {
        var i = 0
        while i < ids.count {
            var b = IndexBatch(); b.deletedIds = Array(ids[i..<min(i + 1000, ids.count)])
            _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: b)
            i += 1000
        }
    }

    /// Recompute and publish a delta, strictly after any in-flight sweep or delta has finished.
    /// Returns false if the change could not be published (the caller retries with backoff).
    @discardableResult
    public func delta() async -> Bool {
        await serialized { [self] in await self.deltaNow() }
    }

    private func deltaNow() async -> Bool {
        guard let before = known else { return false }   // no baseline yet (startup sweep pending/failed): retry
        maybeReprobe()
        let generation = Self.generationNow()
        let now = Set(LibraryIndexer.hiddenOrdinaryIDs())
        let added = Array(now.subtracting(before)), removed = Array(before.subtracting(now))
        guard !added.isEmpty || !removed.isEmpty else { return true }
        do {
            var published = false
            if supportsAPI {
                do {
                    var i = 0
                    repeat {   // chunk large deltas; removals only after all additions are in
                        let add = Array(added[min(i, added.count)..<min(i + 1000, added.count)])
                        let rem = i + 1000 >= added.count ? removed : []
                        _ = try await hub.json(Ack.self, "api/v1/connector/visibility/delta", method: "POST",
                                               body: Delta(hiddenAdd: add, hiddenRemove: rem, generation: generation))
                        i += 1000
                    } while i < added.count
                    published = true
                } catch HubError.http(let code, _) where Self.routeMissing(code) || code == 413 {
                    if Self.routeMissing(code) { supportsAPI = false; lastProbe = Date() }
                }
            }
            if published {
                known = now
            } else {
                if !added.isEmpty { try await deleteFallback(added) }
                // Advance the baseline only by what was actually enforced: removals stay unpublished until the next
                // authoritative sweep (unhidden assets also return through the normal incremental index).
                known = before.union(added)
            }
            log("visibility delta: +\(added.count) hidden, -\(removed.count) unhidden")
            return true
        } catch {
            log("visibility delta failed: \(Connector.errorKey(error)); retrying with backoff")
            return false
        }
    }
}

/// PhotoKit observer with a bounded debounce: fires after 2 s of quiet, but never later than 5 s after the first
/// coalesced change, so a stream of changes cannot postpone privacy enforcement indefinitely.
public final class VisibilityMonitor: NSObject, PHPhotoLibraryChangeObserver, @unchecked Sendable {
    public let engine: VisibilityEngine
    private let lock = NSLock()
    private var pending: DispatchWorkItem?
    private var firstPending: Date?
    static let quiet: TimeInterval = 2, maxDeferral: TimeInterval = 5

    public init(hub: HubClient, log: @escaping (String) -> Void) {
        engine = VisibilityEngine(hub: hub, log: log)
        super.init()
    }

    public func start() { PHPhotoLibrary.shared().register(self) }
    public func stop() { PHPhotoLibrary.shared().unregisterChangeObserver(self) }
    public func sweep() async throws { try await engine.sweep() }

    /// Publishes a delta, retrying failures with backoff 1, 2, 4 … 30 s (up to ~10 min, after which the periodic
    /// authoritative sweep has certainly run). Each retry recomputes from a fresh snapshot.
    func deltaWithRetry() async {
        var delay: UInt64 = 1
        for _ in 0..<25 {
            if await engine.delta() { return }
            try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
            delay = min(delay * 2, 30)
        }
    }

    public func photoLibraryDidChange(_ changeInstance: PHChange) {
        lock.withLock {
            let now = Date()
            let first = firstPending ?? now
            firstPending = first
            let remaining = Self.maxDeferral - now.timeIntervalSince(first)
            if remaining <= 0, pending != nil { return }        // cap reached: let the scheduled run fire
            pending?.cancel()
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.lock.withLock { self.pending = nil; self.firstPending = nil }
                Task { await self.deltaWithRetry() }
            }
            pending = work
            DispatchQueue.global().asyncAfter(deadline: .now() + min(Self.quiet, max(0, remaining)), execute: work)
        }
    }
}
