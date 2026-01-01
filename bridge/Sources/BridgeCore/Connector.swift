// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Photos
import UniformTypeIdentifiers

/// The Mac connector: dials out to the hub, keeps the index current, uploads thumbnails and serves jobs.
/// It never opens a network-reachable listening socket. The only listener is `DirectRelay`'s, bound to 127.0.0.1 and
/// started only when the direct LAN path must bypass a VPN route (docs/NETWORKING.md).
public final class Connector: @unchecked Sendable {
    public static let version = "0.3.0"
    let hub: HubClient
    let indexer: LibraryIndexer
    let media: MediaWorker
    let ledger = ImportLedger()
    let privateGallery = PrivateGallery()
    /// Bounded concurrency for private jobs: excess jobs queue (bounded, with a timeout) instead of failing `busy`.
    let privateJobs = PrivateJobQueue()
    let visibility: VisibilityMonitor   // created once in init (a lazy var could race and create two engines)
    let appleModules: AppleModuleSync   // read-only Calendar/Reminders/Contacts, OFF unless opted in on this Mac
    let log: (String) -> Void
    /// Module providers (docs/MODULES.md, docs/api-reference.md §5c). Read-only actions only.
    let modules: ModuleHost
    /// Append-only Mac-only journal of every change the connector makes to Apple Photos. nil if it could not be
    /// opened (for example a broken chain): imports then fail closed.
    let journal: Journal?
    private var failedThumbs: [String: Date] = [:]
    private var failedDetails: [String: Date] = [:]
    private var detailsSupported = true
    private let thumbLock = NSLock()

    public init(hub: HubClient, log: @escaping (String) -> Void) throws {
        self.hub = hub
        let indexer = LibraryIndexer()
        let media = try MediaWorker()
        self.indexer = indexer
        self.media = media
        self.visibility = VisibilityMonitor(hub: hub, log: log)
        let appleModules = AppleModuleSync(providers: [CalendarProvider(), RemindersProvider(), ContactsProvider()],
                                           settings: .standard, transport: HubModuleTransport(hub: hub),
                                           log: { log($0) })
        self.appleModules = appleModules
        self.log = log
        // One host for every module: the Photos library provider plus the Apple modules (APPLE_MODULES.md §9 adapter).
        self.modules = ModuleHost([LibraryProvider(map: indexer.map, media: media)]
                                  + AppleModuleAdapter.adapters(for: appleModules))
        do { self.journal = try Journal() }
        catch { self.journal = nil; log("photos journal unavailable (\(Self.errorKey(error))); imports are refused") }
    }

    // MARK: Pairing

    public static func pair(uri: String, name: String) async throws -> ConnectorConfig {
        let p = try PairingURI.parse(uri)
        let ca = try await HubClient.fetchPinnedCA(baseURL: p.baseURL, expectedSHA256: p.caSHA256)
        let client = try HubClient(baseURL: p.baseURL, caDER: ca, token: nil)
        let reply = try await client.json(PairReply.self, "api/v1/pair", method: "POST",
                                          body: PairRequest(code: p.code, clientName: name, platform: "macos", appVersion: version))
        guard reply.role == "connector" else { throw HubError.http(403, "pairing code is not for a connector") }
        let cfg = ConnectorConfig(hubURL: p.baseURL, caSHA256: p.caSHA256, clientID: reply.clientId)
        try ConnectorStore.save(config: cfg, caDER: ca, token: reply.token)
        return cfg
    }

    // MARK: Run loop

    public func run() async {
        Task { await self.appleModules.run() }   // independent of the Photos permission
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard status == .authorized else {
            log("Photos access not granted (status \(status.rawValue)); heartbeating as unauthorized")
            while true { await heartbeat(authorized: false); try? await Task.sleep(nanoseconds: 20_000_000_000) }
        }
        await withTaskGroup(of: Void.self) { g in
            g.addTask { await self.loop(every: 20, "heartbeat") { await self.heartbeat(authorized: true) } }
            self.visibility.start()   // PhotoKit change observer: immediate hide/unhide propagation
            g.addTask { await self.indexLoop() }
            g.addTask { await self.loop(every: 1, "jobs") { try await self.serveJobs() } }
        }
    }

    func loop(every seconds: UInt64, _ name: String, _ body: @escaping () async throws -> Void) async {
        var backoff: UInt64 = 1
        while !Task.isCancelled {
            do { try await body(); backoff = 1; try? await Task.sleep(nanoseconds: seconds * 1_000_000_000) }
            catch {
                log("\(name): \(Self.errorKey(error))")
                try? await Task.sleep(nanoseconds: backoff * 1_000_000_000)
                backoff = min(backoff * 2, 60)
            }
        }
    }

    private var sweepInFlight = false
    private var lastOnDemandSweep = Date.distantPast
    private let sweepLock = NSLock()
    static let onDemandSweepMinInterval: TimeInterval = 60, onDemandRetryAfterFailure: TimeInterval = 15

    /// A sweep is bounded by the HubClient's per-request timeout (60 s) on each chunk; no outer watchdog (an outer
    /// cancellation could not stop the serialized work and would only misreport state).
    func sweepWithWatchdog() async throws { try await hiddenSweep() }

    func heartbeat(authorized: Bool) async {
        do {
            let reply = try await hub.json(HeartbeatReply.self, "api/v1/connector/heartbeat", method: "POST",
                                           body: Heartbeat(version: Self.version, photosAuthorized: authorized, libraryAvailable: authorized,
                                                           modules: await modules.states(photosAuthorized: authorized)))
            if reply.sweepRequired != nil { await visibility.engine.hubAdvertisesVisibility() }
            // Hub restarted, restored or close to expiry: re-verify visibility now (one sweep at a time).
            if authorized, reply.sweepRequired == true {
                // Rate-limited (≥ 60 s apart), one at a time, and bounded by a watchdog.
                // Single-flight; spaced ≥ 60 s after a SUCCESSFUL sweep, retried 15 s after a failure.
                let start = sweepLock.withLock { () -> Bool in
                    if sweepInFlight || Date() < lastOnDemandSweep { return false }
                    sweepInFlight = true; return true
                }
                if start {
                    Task {
                        var ok = false
                        do { try await self.sweepWithWatchdog(); ok = true }
                        catch { self.log("on-demand sweep failed: \(Self.errorKey(error)); retry in 15 s") }
                        let next = Date().addingTimeInterval(ok ? Self.onDemandSweepMinInterval : Self.onDemandRetryAfterFailure)
                        self.sweepLock.withLock { self.sweepInFlight = false; self.lastOnDemandSweep = next }
                    }
                }
            }
        } catch { log("heartbeat: \(Self.errorKey(error))") }
    }

    // MARK: Index

    func indexLoop() async {
        var synced = false
        var lastSweep: Date?
        await loop(every: 60, "index") {
            // PRIVACY: verify visibility BEFORE anything else, then every 5 minutes (well inside the strict 15-min window).
            if lastSweep.map({ Date().timeIntervalSince($0) >= 300 }) ?? true {
                try await self.sweepWithWatchdog(); lastSweep = Date()
            }
            if !synced { try await self.initialSync(); synced = true }
            else { try await self.incremental() }
            try await self.uploadMissingThumbs()
            await self.backfillDetails()
        }
    }

    // MARK: Detail backfill

    /// EXIF and file facts for images the hub has no detail for (`GET /connector/details/missing`), at most
    /// `maxPerPass` per index pass, two at a time. Failures are retried after 24 h. Never throws: an older hub without
    /// the route (404) just turns the backfill off, so it can never stall indexing.
    func backfillDetails(maxPerPass: Int = 500) async {
        guard detailsSupported else { return }
        do {
            let missing = try await hub.json(MissingThumbs.self, "api/v1/connector/details/missing",
                                             query: [URLQueryItem(name: "limit", value: String(maxPerPass))])
            let now = Date()
            let todo = thumbLock.withLock {
                failedDetails = failedDetails.filter { now.timeIntervalSince($0.value) < 86_400 }
                return missing.ids.filter { failedDetails[$0] == nil }
            }
            guard !todo.isEmpty else { return }
            var records: [AssetRecord] = []
            var errors: [String: Int] = [:]
            for chunk in stride(from: 0, to: todo.count, by: 2).map({ Array(todo[$0..<min($0 + 2, todo.count)]) }) {
                await withTaskGroup(of: (String, Result<AssetRecord, Error>).self) { g in
                    for id in chunk {
                        g.addTask {
                            do {
                                guard let local = await self.indexer.map.local(for: id) else { throw MediaError.assetNotFound }
                                let (asset, info) = try await self.media.detail(local: local)
                                guard self.media.stillVisible(local) else { throw MediaError.assetNotFound }
                                return (id, .success(self.indexer.record(for: asset, detail: info)))
                            } catch { return (id, .failure(error)) }
                        }
                    }
                    for await (id, result) in g {
                        switch result {
                        case .success(let r): records.append(r)
                        case .failure(let e):
                            errors[Self.errorKey(e), default: 0] += 1
                            thumbLock.withLock { failedDetails[id] = Date() }
                        }
                    }
                }
                if records.count >= 100 { try await sendDetail(&records) }
            }
            try await sendDetail(&records)
            if !errors.isEmpty { log("detail failures this pass: \(errors)") }
        } catch HubError.http(404, _) {
            detailsSupported = false
            log("hub has no detail backfill route; detail backfill off until restart")
        } catch {
            log("detail backfill: \(Self.errorKey(error))")
        }
    }

    private func sendDetail(_ records: inout [AssetRecord]) async throws {
        guard !records.isEmpty else { return }
        var b = IndexBatch(); b.assets = records
        let ids = records.map(\.id)
        records.removeAll()
        do { _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: b) }
        catch HubError.http(422, _) {
            // The hub refused a value in this batch: retry these assets tomorrow instead of on every pass.
            thumbLock.withLock { for id in ids { failedDetails[id] = Date() } }
            log("detail batch refused by the hub (422); \(ids.count) assets retried in 24 h")
        }
    }

    /// Authoritative visibility sweep (docs/api-reference.md §5b): every hidden asset becomes a tombstone on the hub, which purges
    /// index rows, album membership, thumbnails and cached previews/originals, and refreshes `verified_at`.
    func hiddenSweep() async throws {
        for id in LibraryIndexer.hiddenOrdinaryIDs() { await indexer.map.remove(id) }
        try await visibility.sweep()
    }

    func initialSync() async throws {
        let state = try await hub.json(IndexState.self, "api/v1/connector/index/state")
        if let t = state.cursorToken, let token = LibraryIndexer.decode(token: t), (state.assets ?? 0) > 0 {
            let n = await indexer.rebuildMap()
            log("resuming from stored change token; \(n) assets mapped")
            try await sendChanges(since: token)
            return
        }
        let start = indexer.currentToken
        let started = Date()
        let total = try await indexer.fullScan { batch in
            var b = IndexBatch(); b.assets = batch
            _ = try await self.hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: b)
        }
        try await sendAlbums()
        var final = IndexBatch(); final.cursorToken = LibraryIndexer.encode(token: start)
        _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: final)
        log("full index sent: \(total) assets in \(Int(Date().timeIntervalSince(started))) s")
        // Changes that happened during the scan are picked up by the next incremental pass from `start`.
    }

    func incremental() async throws {
        let state = try await hub.json(IndexState.self, "api/v1/connector/index/state")
        guard let t = state.cursorToken, let token = LibraryIndexer.decode(token: t) else { try await initialSync(); return }
        try await sendChanges(since: token)
    }

    func sendChanges(since token: PHPersistentChangeToken) async throws {
        let next = indexer.currentToken
        guard let changes = await indexer.changes(since: token) else {
            log("change token expired; running a full scan")
            var reset = IndexBatch(); reset.cursorToken = nil
            let total = try await indexer.fullScan { batch in
                var b = IndexBatch(); b.assets = batch
                _ = try await self.hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: b)
            }
            try await sendAlbums()
            var final = IndexBatch(); final.cursorToken = LibraryIndexer.encode(token: next)
            _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: final)
            log("full rescan sent: \(total) assets")
            return
        }
        var i = 0
        repeat {
            var b = IndexBatch()
            b.assets = Array(changes.upserts[min(i, changes.upserts.count)..<min(i + 1000, changes.upserts.count)])
            if i == 0 { b.deletedIds = changes.deleted }
            let last = i + 1000 >= changes.upserts.count
            if last { b.cursorToken = LibraryIndexer.encode(token: next) }
            if !b.assets.isEmpty || !b.deletedIds.isEmpty || last {
                _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: b)
            }
            i += 1000
        } while i < changes.upserts.count
        if !changes.upserts.isEmpty || !changes.deleted.isEmpty {
            try await sendAlbums()
            log("incremental: \(changes.upserts.count) upserts, \(changes.deleted.count) removals")
        }
    }

    func sendAlbums() async throws {
        let (albums, members) = await indexer.albums()
        var b = IndexBatch(); b.albums = albums
        _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: b)
        var chunk: [String: [String]] = [:], size = 0
        for (album, ids) in members {
            chunk[album] = ids; size += ids.count
            if size >= 20_000 {
                var m = IndexBatch(); m.albumMembers = chunk
                _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: m)
                chunk = [:]; size = 0
            }
        }
        if !chunk.isEmpty {
            var m = IndexBatch(); m.albumMembers = chunk
            _ = try await hub.json(Ack.self, "api/v1/connector/index", method: "POST", body: m)
        }
    }

    func uploadMissingThumbs() async throws {
        var done = 0
        let started = Date()
        while true {
            let missing = try await hub.json(MissingThumbs.self, "api/v1/connector/thumbs/missing",
                                             query: [URLQueryItem(name: "limit", value: "500")])
            let now = Date()
            let todo = thumbLock.withLock {
                failedThumbs = failedThumbs.filter { now.timeIntervalSince($0.value) < 3600 } // retry failures after 1 h
                return missing.ids.filter { failedThumbs[$0] == nil }
            }
            if todo.isEmpty {
                if done > 0 { log("thumbnails: \(done) uploaded in \(Int(Date().timeIntervalSince(started))) s") }
                return
            }
            var errors: [String: Int] = [:]
            let errLock = NSLock()
            await withTaskGroup(of: Bool.self) { g in
                var running = 0
                for id in todo {
                    if running >= 4 { if await g.next() == true { done += 1 }; running -= 1 }
                    running += 1
                    g.addTask {
                        do {
                            guard let local = await self.indexer.map.local(for: id) else { throw MediaError.assetNotFound }
                            let jpeg = try await self.media.thumbnail(local: local)
                            guard self.media.stillVisible(local) else { throw MediaError.assetNotFound }  // hidden meanwhile
                            try await self.putWithRetry("api/v1/connector/assets/\(id)/thumb", data: jpeg)
                            return true
                        } catch {
                            let key = Self.errorKey(error)
                            errLock.withLock { errors[key, default: 0] += 1 }
                            self.thumbLock.withLock { self.failedThumbs[id] = Date() }
                            return false
                        }
                    }
                }
                for await ok in g where ok { done += 1 }
            }
            if !errors.isEmpty { log("thumbnail failures this batch: \(errors)") }
        }
    }

    /// PUT with back-off on 429/503 (honours the hub's rate limit instead of dropping work).
    func putWithRetry(_ path: String, data: Data) async throws {
        var delay: UInt64 = 1
        for attempt in 0..<6 {
            do { try await hub.put(path, data: data, contentType: "image/jpeg"); return }
            catch HubError.http(let code, _) where (code == 429 || code == 503) && attempt < 5 {
                try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
                delay = min(delay * 2, 30)
            }
        }
    }

    /// Short, privacy-safe error category (no identifiers or filenames).
    public static func errorKey(_ error: Error) -> String {
        if let p = error as? PrivateError { return p.description }
        if let m = error as? MediaError { return m.description }
        if let m = error as? ModuleTaskError { return m.description }
        if let m = error as? ModuleTaskFailure { return m.description }
        if let j = error as? JournalError { return j.description }
        if let w = error as? WriteBackError { return w.description }
        if let i = error as? ConnectorInstanceError { return i.description }
        if case HubError.http(let code, _) = error { return "http_\(code)" }
        let ns = error as NSError
        return "\(ns.domain)#\(ns.code)"
    }

    /// The hub's private fail category format `[a-z0-9_.#-]{1,64}` (docs/api-reference.md §5a): lowercased, other characters → `_`.
    public static func privateCategory(_ error: Error) -> String {
        let allowed = Set("abcdefghijklmnopqrstuvwxyz0123456789_.#-")
        let mapped = String(errorKey(error).lowercased().map { allowed.contains($0) ? $0 : "_" }.prefix(64))
        return mapped.isEmpty ? "error" : mapped
    }

    // MARK: Jobs

    func serveJobs() async throws {
        let list = try await hub.json(JobList.self, "api/v1/connector/jobs", query: [URLQueryItem(name: "wait", value: "25")], longPoll: true)
        await withTaskGroup(of: Void.self) { g in
            for job in list.jobs { g.addTask { await self.handle(job) } }
        }
    }

    func complete(_ job: Job, ok: Bool, assetID: String? = nil, error: String? = nil) async {
        do {
            _ = try await hub.json(Ack.self, "api/v1/connector/jobs/\(job.jobId)/complete", method: "POST",
                                   body: JobCompletion(ok: ok, photosAssetId: assetID, error: error))
        } catch { log("complete \(job.kind): \(Self.errorKey(error))") }
    }

    /// Private gallery jobs (docs/api-reference.md §5a): answered straight back to the hub's in-memory relay. Nothing is persisted
    /// and private ids are never logged.
    func handlePrivate(_ job: Job) async {
        // The job id is only ever used in the hub URL; it must be the hub's shape (hex 32).
        guard job.jobId.range(of: "^[0-9a-f]{32}$", options: .regularExpression) != nil else { return }
        let path = "api/v1/connector/private/\(job.jobId)"
        let kind = ["private.list", "private.thumb", "private.preview", "private.original"].contains(job.kind) ? job.kind : "private.unknown"
        func fail(_ error: Error) async {
            await privateGallery.dropImage()   // review M3: no cached original outlives a failed job (incl. a failed PUT)
            let category = Self.privateCategory(error)
            log("private job \(kind) failed: \(category)")   // kind + category only, never ids or ranges
            _ = try? await hub.json(Ack.self, "\(path)/fail", method: "POST", body: PrivateFailure(error: category))
        }
        // Fail closed unless the user chose a scope locally on this Mac.
        guard PrivateScopeSetting.current != .off else {
            await privateGallery.clear()
            await fail(PrivateError.disabledOnMac)
            return
        }
        do {
            let request = try PrivateRequest.parse(job)
            let responder = PrivateResponder(gallery: privateGallery, media: PhotoKitPrivateMedia(worker: media),
                                             localScope: { PrivateScopeSetting.current })
            // Queued behind at most `maxRunning` jobs; `busy` only when the queue is full or the wait timed out. The
            // responder re-reads the local scope and re-checks isHidden after the wait, so queueing relaxes nothing.
            try await privateJobs.run {
                let answer = try await responder.answer(request, hubScope: job.scope)
                try await hub.put("\(path)/content", data: answer.data, contentType: answer.contentType,
                                  headers: answer.headers)
            }
        } catch {
            await fail(error)
        }
    }

    func handle(_ job: Job) async {
        if job.kind.hasPrefix("private.") { await handlePrivate(job); return }
        if let taskID = job.taskId {
            // Module task (docs/api-reference.md §5c): answered only through the task routes. Every module (Photos library and the
            // Apple modules) is routed by `ModuleHost`.
            if let task = ModuleTask(job: job) { await modules.run(task, hub: hub, log: log) }
            else if ModuleTask.isValidTaskID(taskID) {
                _ = try? await hub.json(Ack.self, "api/v1/connector/tasks/\(taskID)/complete", method: "POST",
                                        body: TaskCompletion(ok: false, result: nil, error: "malformed_task"))
            }
            return
        }
        do {
            switch job.kind {
            case "fetch_preview":
                guard let id = job.assetId, let local = await indexer.map.local(for: id) else { throw MediaError.assetNotFound }
                let jpeg = try await media.preview(local: local)
                guard media.stillVisible(local) else { throw MediaError.assetNotFound }  // hidden while rendering
                try await hub.put("api/v1/connector/jobs/\(job.jobId)/content", data: jpeg, contentType: "image/jpeg",
                                  headers: ["X-Content-SHA256": SHA256Hex.of(jpeg), "X-Filename": "preview.jpg"])
            case "fetch_original":
                guard let id = job.assetId, let local = await indexer.map.local(for: id) else { throw MediaError.assetNotFound }
                let file = try await media.original(local: local)
                defer { media.discard(file.url) }
                guard media.stillVisible(local) else { throw MediaError.assetNotFound }  // hidden while downloading
                let safeName = file.filename.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(CharacterSet(charactersIn: ".-_"))) ?? "original"
                try await hub.putFile("api/v1/connector/jobs/\(job.jobId)/content", file: file.url, contentType: file.mime,
                                      headers: ["X-Content-SHA256": file.sha256, "X-Filename": safeName])
            case "import_upload":
                guard let uploadID = job.uploadId else { throw MediaError.assetNotFound }
                let (raw, resp) = try await hub.download("api/v1/connector/uploads/\(uploadID)/content", into: media.workDir)
                let type = resp.value(forHTTPHeaderField: "Content-Type") ?? ""
                let name = Self.filename(from: resp.value(forHTTPHeaderField: "Content-Disposition"))
                    ?? resp.value(forHTTPHeaderField: "X-Filename").flatMap { Self.filename(from: "filename=\($0)") }
                // PhotoKit infers the resource type from the file extension (PHPhotosError 3302 without one).
                let file = raw.appendingPathExtension(Self.fileExtension(mime: type, filename: name))
                try FileManager.default.moveItem(at: raw, to: file)
                defer { media.discard(file) }
                // Every PhotoKit change is journaled on the Mac before and after it happens; no journal, no import.
                guard let journal else { throw JournalError.unavailable }
                let sha = resp.value(forHTTPHeaderField: "X-Content-SHA256")
                var intent = ["upload_id": uploadID, "media": type.hasPrefix("video/") ? "video" : "image"]
                if let sha, sha.range(of: "^[0-9a-fA-F]{64}$", options: .regularExpression) != nil { intent["sha256"] = sha.lowercased() }
                try await journal.append(action: "import", phase: "intent", ref: job.jobId, detail: intent)
                let local: String
                do {
                    local = try await media.importFile(file, sha256: sha, isVideo: type.hasPrefix("video/"), filename: name,
                                                       ledger: ledger)
                } catch {
                    _ = try? await journal.append(action: "import", phase: "outcome", ref: job.jobId,
                                                  outcome: Self.errorKey(error))
                    throw error
                }
                let assetID = AssetID.make(local)
                try await journal.append(action: "import", phase: "outcome", ref: job.jobId, assetIds: [assetID], outcome: "ok")
                await indexer.map.set(assetID, local)
                await complete(job, ok: true, assetID: assetID)
                log("import confirmed in Apple Photos")
                return
            default:
                throw MediaError.importFailed("unknown job kind")
            }
        } catch {
            log("job \(job.kind) failed: \(Self.errorKey(error))")
            // The hub only gets a short category: never local paths or library details.
            await complete(job, ok: false, error: Self.errorKey(error))
        }
    }

    /// File extension for an import, from the upload's MIME type, else its original filename, else "bin".
    static func fileExtension(mime: String, filename: String?) -> String {
        let base = mime.split(separator: ";").first.map { $0.trimmingCharacters(in: .whitespaces).lowercased() } ?? ""
        if let ext = UTType(mimeType: base)?.preferredFilenameExtension { return ext }
        if let n = filename, !(n as NSString).pathExtension.isEmpty,
           (n as NSString).pathExtension.range(of: #"^[A-Za-z0-9]{1,8}$"#, options: .regularExpression) != nil {
            return (n as NSString).pathExtension.lowercased()
        }
        return "bin"
    }

    static func filename(from disposition: String?) -> String? {
        guard let d = disposition, let r = d.range(of: "filename=") else { return nil }
        let name = d[r.upperBound...].trimmingCharacters(in: CharacterSet(charactersIn: "\"; "))
        let base = (name as NSString).lastPathComponent
        return base.isEmpty || base.hasPrefix(".") ? nil : base
    }
}
