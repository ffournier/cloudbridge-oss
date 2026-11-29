// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
import CoreGraphics
import ImageIO
import Photos
import UniformTypeIdentifiers
@testable import BridgeCore

/// Connector viewer data and the module platform: EXIF extraction, wire encoding, subtypes and smart albums, module tasks, the
/// library provider, the write-back switch and the Photos journal. Synthetic data only; no Photos library access.
final class TrackTwoTests: XCTestCase {
    var tmp: URL!

    override func setUpWithError() throws {
        tmp = FileManager.default.temporaryDirectory.appendingPathComponent("cb-t2-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws { try? FileManager.default.removeItem(at: tmp) }

    // MARK: EXIF

    /// A synthetic JPEG carrying synthetic EXIF/TIFF metadata.
    func jpegWithExif(_ tiff: [CFString: Any], _ exif: [CFString: Any]) throws -> Data {
        let src = try SyntheticImage.makeJPEG(label: "synthetic", width: 64, height: 48)
        let image = CGImageSourceCreateImageAtIndex(CGImageSourceCreateWithData(src as CFData, nil)!, 0, nil)!
        let out = NSMutableData()
        let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(dest, image, [kCGImagePropertyTIFFDictionary: tiff,
                                                 kCGImagePropertyExifDictionary: exif] as CFDictionary)
        XCTAssertTrue(CGImageDestinationFinalize(dest))
        return out as Data
    }

    func testExifIsReadFromImageData() throws {
        let data = try jpegWithExif(
            [kCGImagePropertyTIFFMake: "SynthCam", kCGImagePropertyTIFFModel: "S1 Test"],
            [kCGImagePropertyExifLensModel: "Synthetic 4.2mm f/2.2", kCGImagePropertyExifISOSpeedRatings: [200],
             kCGImagePropertyExifExposureTime: 0.01, kCGImagePropertyExifFNumber: 2.2,
             kCGImagePropertyExifFocalLength: 4.2, kCGImagePropertyExifFocalLenIn35mmFilm: 28,
             kCGImagePropertyExifExposureBiasValue: -0.3, kCGImagePropertyExifFlash: 1])
        let e = try XCTUnwrap(AssetDetail.exif(from: data))
        XCTAssertEqual(e.make, "SynthCam")
        XCTAssertEqual(e.model, "S1 Test")
        XCTAssertEqual(e.lens, "Synthetic 4.2mm f/2.2")
        XCTAssertEqual(e.iso, 200)
        XCTAssertEqual(e.exposure ?? 0, 0.01, accuracy: 1e-6)
        XCTAssertEqual(e.aperture ?? 0, 2.2, accuracy: 1e-6)
        XCTAssertEqual(e.focalLength ?? 0, 4.2, accuracy: 1e-6)
        XCTAssertEqual(e.focalLength35mm, 28)
        XCTAssertEqual(e.exposureBias ?? 0, -0.3, accuracy: 1e-6)
        XCTAssertEqual(e.flash, true)
    }

    func testNoExifGivesNil() throws {
        XCTAssertNil(AssetDetail.exif(from: try SyntheticImage.makeJPEG(label: "plain", width: 32, height: 32)))
        XCTAssertNil(AssetDetail.exif(from: Data("not an image".utf8)))
    }

    func testExifValuesAreClampedToWhatTheHubAccepts() {
        let e = AssetDetail.exif(properties: [
            kCGImagePropertyTIFFDictionary: [kCGImagePropertyTIFFMake: "  " + String(repeating: "x", count: 500) + "\n",
                                             kCGImagePropertyTIFFModel: "   "],
            kCGImagePropertyExifDictionary: [kCGImagePropertyExifExposureTime: -1.0,
                                             kCGImagePropertyExifFNumber: Double.nan,
                                             kCGImagePropertyExifExposureBiasValue: 1000.0,
                                             kCGImagePropertyExifFlash: 16,       // flash did not fire
                                             kCGImagePropertyExifISOSpeedRatings: "junk"],
        ])
        XCTAssertEqual(e.make?.count, AssetDetail.maxText)
        XCTAssertNil(e.model)
        XCTAssertNil(e.exposure)
        XCTAssertNil(e.aperture)
        XCTAssertNil(e.exposureBias)
        XCTAssertNil(e.iso)
        XCTAssertEqual(e.flash, false)
    }

    // MARK: Wire encoding

    func json(_ v: some Encodable) throws -> [String: Any] {
        try JSONSerialization.jsonObject(with: JSONEncoder.hub.encode(AnyEncodable(v))) as! [String: Any]
    }

    func testAssetRecordEncodesTrackTwoFieldsAndOmitsNil() throws {
        var r = AssetRecord(id: "a", createdAt: "2026-01-01T00:00:00Z", mediaType: "image", subtypes: ["live"], width: 1,
                            height: 1, durationS: nil, favorite: false, filename: nil, uti: nil, fileSize: nil, location: nil)
        var plain = try json(r)
        for k in ["exif", "modified_at", "has_adjustments", "burst_id", "has_live_video", "filename", "file_size"] {
            XCTAssertNil(plain[k], k)   // absent, so the hub keeps what it has
        }
        r.exif = ExifRecord(make: "SynthCam", focalLength: 4.2, focalLength35mm: 26, exposureBias: 0.5, flash: false)
        r.hasAdjustments = true; r.burstId = "b"; r.representsBurst = true; r.playbackStyle = "live_photo"
        r.sourceType = "user_library"; r.hasLiveVideo = true; r.modifiedAt = "2026-01-02T00:00:00Z"; r.fileSize = 42
        plain = try json(r)
        let exif = try XCTUnwrap(plain["exif"] as? [String: Any])
        XCTAssertEqual(Set(exif.keys), ["make", "focal_length", "focal_length_35mm", "exposure_bias", "flash"])
        XCTAssertEqual(plain["has_adjustments"] as? Bool, true)
        XCTAssertEqual(plain["represents_burst"] as? Bool, true)
        XCTAssertEqual(plain["playback_style"] as? String, "live_photo")
        XCTAssertEqual(plain["has_live_video"] as? Bool, true)
        XCTAssertEqual(plain["modified_at"] as? String, "2026-01-02T00:00:00Z")
        XCTAssertEqual(plain["file_size"] as? Int, 42)
    }

    func testAlbumAndHeartbeatEncoding() throws {
        let a = AlbumRecord(id: "x", title: "t", kind: "smart", parentId: nil, count: 1, coverId: nil, smartType: "live_photos")
        XCTAssertEqual(try json(a)["smart_type"] as? String, "live_photos")
        let hb = Heartbeat(version: "v", photosAuthorized: true, libraryAvailable: true,
                           modules: ["library": ModuleState(available: true, authorized: true, version: "1")])
        let mods = try XCTUnwrap(try json(hb)["modules"] as? [String: [String: Any]])
        XCTAssertEqual(mods["library"]?["available"] as? Bool, true)
        XCTAssertNil(try json(Heartbeat(version: "v", photosAuthorized: true, libraryAvailable: true))["modules"])
    }

    // MARK: Subtypes, smart albums, v5 enum names

    func testSubtypeNames() {
        XCTAssertEqual(LibraryIndexer.subtypeNames([.photoLive, .photoHDR]), ["live", "hdr"])
        XCTAssertEqual(LibraryIndexer.subtypeNames([.videoHighFrameRate, .videoTimelapse, .videoCinematic, .videoScreenRecording]),
                       ["slomo", "timelapse", "cinematic", "screen_recording"])
        // PhotoAnimation by raw value (1 << 6): its Swift name is missing in the macOS 26 SDK.
        XCTAssertEqual(LibraryIndexer.subtypeNames([PHAssetMediaSubtype(rawValue: 1 << 6), .spatialMedia, .photoDepthEffect, .photoScreenshot]),
                       ["screenshot", "portrait", "animated", "spatial"])
        XCTAssertEqual(LibraryIndexer.subtypeNames([.videoStreamed]), [])
    }

    func testSmartAlbumTableIsDocumentedOnlyAndMatchesTheHub() {
        // The hub's accepted set (hub/cloudbridge_hub/modules/library.py SMART_TYPES), minus "generic" (user albums).
        let hub: Set<String> = ["favorites", "recently_added", "videos", "selfies", "live_photos", "portrait", "panoramas",
                                "timelapses", "slomo", "bursts", "screenshots", "screen_recordings", "animated",
                                "long_exposures", "raw", "cinematic", "spatial", "unable_to_upload", "generic"]
        let list = LibraryIndexer.exposedSmartAlbums
        let names = list.map(\.1)
        XCTAssertEqual(Set(names).count, names.count)
        XCTAssertTrue(Set(names).isSubset(of: hub))
        let subtypes = Set(list.map(\.0))
        XCTAssertTrue(subtypes.isDisjoint(with: LibraryIndexer.neverExposedSmartAlbums))
        XCTAssertFalse(subtypes.contains(.smartAlbumAllHidden))
        XCTAssertFalse(subtypes.contains(.smartAlbumUserLibrary))
        XCTAssertFalse(subtypes.contains(.smartAlbumGeneric))
        XCTAssertGreaterThanOrEqual(list.count, 17)
    }

    func testV5EnumNamesAndOpaqueBurstID() {
        XCTAssertEqual(AssetDetail.playbackStyle(.livePhoto), "live_photo")
        XCTAssertEqual(AssetDetail.playbackStyle(.videoLooping), "video_looping")
        XCTAssertNil(AssetDetail.playbackStyle(.unsupported))
        XCTAssertEqual(AssetDetail.sourceType(.typeUserLibrary), "user_library")
        XCTAssertEqual(AssetDetail.sourceType(.typeCloudShared), "cloud_shared")
        XCTAssertNil(AssetDetail.sourceType([]))
        let raw = "SYNTHETIC-BURST-UUID-0001"
        let b = try! XCTUnwrap(AssetDetail.burstID(raw))
        XCTAssertNotNil(b.range(of: "^[a-z2-7]{26}$", options: .regularExpression))
        XCTAssertNotEqual(b, AssetID.make(raw))   // own namespace
        XCTAssertFalse(b.contains("BURST"))
        XCTAssertNil(AssetDetail.burstID(""))
        XCTAssertEqual(AssetDetail.adjustmentFormat("com.apple.photo"), "com.apple.photo")
        XCTAssertNil(AssetDetail.adjustmentFormat("has space"))
        XCTAssertNil(AssetDetail.adjustmentFormat(String(repeating: "a", count: 129)))
    }

    // MARK: Module tasks (docs/api-reference.md §5c)

    let tid = String(repeating: "ab", count: 16)
    let aid = String(repeating: "a", count: 26)

    func testModuleTaskDecodesFromLongPoll() throws {
        let body = #"{"jobs":[{"job_id":"\#(tid)","task_id":"\#(tid)","kind":"library.fetch_live","module":"library","payload":{"version":"original"},"asset_ids":["\#(aid)"]},{"job_id":"j2","kind":"fetch_preview","asset_id":"\#(aid)"}]}"#
        let d = JSONDecoder(); d.keyDecodingStrategy = .convertFromSnakeCase
        let list = try d.decode(JobList.self, from: Data(body.utf8))
        let t = try XCTUnwrap(ModuleTask(job: list.jobs[0]))
        XCTAssertEqual(t, ModuleTask(taskId: tid, module: "library", action: "fetch_live",
                                     payload: ["version": .string("original")], assetIds: [aid]))
        XCTAssertNil(ModuleTask(job: list.jobs[1]))            // an ordinary job is not a task
        XCTAssertNil(list.jobs[1].taskId)
    }

    func testMalformedTasksAreRejected() throws {
        let d = JSONDecoder(); d.keyDecodingStrategy = .convertFromSnakeCase
        for body in [
            #"{"job_id":"\#(tid)","task_id":"\#(tid)","kind":"drive.fetch","module":"library"}"#,       // module mismatch
            #"{"job_id":"other","task_id":"\#(tid)","kind":"library.fetch_live","module":"library"}"#,  // job_id != task_id
            #"{"job_id":"../x","task_id":"../x","kind":"library.fetch_live","module":"library"}"#,      // bad id
            #"{"job_id":"\#(tid)","task_id":"\#(tid)","kind":"library.a.b","module":"library"}"#,      // bad kind
        ] {
            XCTAssertNil(ModuleTask(job: try d.decode(Job.self, from: Data(body.utf8))), body)
        }
    }

    final class FakeProvider: ModuleProvider, @unchecked Sendable {
        let moduleID = "demo"
        let readActions: Set<String> = ["read"]
        func state() async -> ModuleState { ModuleState(available: true, authorized: true, version: "1") }
        func handle(_ task: ModuleTask) async throws -> ModuleTaskOutcome { .done(result: nil) }
    }

    func testHostRoutesOnlyDeclaredReadActions() async throws {
        let host = ModuleHost([FakeProvider()])
        XCTAssertNoThrow(try host.route(ModuleTask(taskId: tid, module: "demo", action: "read")))
        XCTAssertThrowsError(try host.route(ModuleTask(taskId: tid, module: "demo", action: "set_favorite"))) {
            XCTAssertEqual($0 as? ModuleTaskError, .actionNotAllowed)
        }
        XCTAssertThrowsError(try host.route(ModuleTask(taskId: tid, module: "other", action: "read"))) {
            XCTAssertEqual($0 as? ModuleTaskError, .unknownModule)
        }
        let on = await host.states(photosAuthorized: true)
        XCTAssertEqual(on["demo"]?.available, true)
        let off = await host.states(photosAuthorized: false)
        XCTAssertEqual(off["demo"]?.available, false)
        XCTAssertEqual(off["demo"]?.reason, "photos_not_authorized")
        XCTAssertEqual(Connector.errorKey(ModuleTaskError.actionNotAllowed), "action_not_allowed")
    }

    func testLibraryProviderValidatesBeforeTouchingPhotoKit() async throws {
        typealias P = LibraryProvider
        func task(_ action: String, _ payload: [String: JSONValue], _ ids: [String]? = nil) -> ModuleTask {
            ModuleTask(taskId: tid, module: "library", action: action, payload: payload, assetIds: ids ?? [aid])
        }
        XCTAssertEqual(try P.parse(task("fetch_live", [:])).0, .live(current: true))
        XCTAssertEqual(try P.parse(task("fetch_live", ["version": .string("original")])).0, .live(current: false))
        XCTAssertEqual(try P.parse(task("fetch_variant", ["variant": .string("original_current")])).0, .originalCurrent)
        XCTAssertEqual(try P.parse(task("fetch_variant", ["variant": .string("preview_original")])).0, .previewOriginal)
        for bad in [task("fetch_live", ["version": .string("edited")]), task("fetch_variant", [:]),
                    task("fetch_variant", ["variant": .number(1)]), task("fetch_live", [:], []),
                    task("fetch_live", [:], [aid, aid]), task("fetch_live", [:], ["../etc/passwd"])] {
            XCTAssertThrowsError(try P.parse(bad)) { XCTAssertEqual($0 as? ModuleTaskError, .invalidPayload) }
        }
        XCTAssertThrowsError(try P.parse(task("delete", [:]))) { XCTAssertEqual($0 as? ModuleTaskError, .actionNotAllowed) }
        // A valid task for an asset the map does not hold (hidden, deleted, unknown) is never resolved.
        let provider = P(map: AssetMap(), media: try MediaWorker())
        do { _ = try await provider.handle(task("fetch_live", [:])); XCTFail("expected assetNotFound") }
        catch { XCTAssertEqual(Connector.errorKey(error), "asset_not_found") }
        XCTAssertEqual(provider.readActions, ["fetch_live", "fetch_variant"])
    }

    func testFilenameResult() {
        XCTAssertEqual(LibraryProvider.filenameResult("IMG_0001.JPG"), ["filename": "IMG_0001.JPG"])
        XCTAssertEqual(LibraryProvider.filenameResult("../../x/FullSizeRender.heic"), ["filename": "FullSizeRender.heic"])
        XCTAssertNil(LibraryProvider.filenameResult(".hidden"))
        XCTAssertNil(LibraryProvider.filenameResult(""))
        XCTAssertEqual(LibraryProvider.filenameResult("a\"b\nc"), ["filename": "abc"])
    }

    // MARK: WriteBackSetting

    func testWriteBackIsOffByDefaultAndBoundToThePairing() throws {
        // The binding rules of the (future) switch, exercised with the release gate opened in the test only.
        let url = tmp.appendingPathComponent("write-back.json")
        let cfg = ConnectorConfig(hubURL: URL(string: "https://192.0.2.1:8640")!, caSHA256: String(repeating: "c", count: 64),
                                  clientID: "client-a")
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: cfg, available: true))
        XCTAssertThrowsError(try WriteBackSetting.set(true, at: url, config: nil, available: true))
        try WriteBackSetting.set(true, at: url, config: cfg, available: true)
        XCTAssertTrue(WriteBackSetting.isEnabled(at: url, config: cfg, available: true))
        let mode = try FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as? Int
        XCTAssertEqual(mode, 0o600)
        var other = cfg; other.clientID = "client-b"
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: other, available: true))   // re-paired: consent does not carry over
        var otherCA = cfg; otherCA.caSHA256 = String(repeating: "d", count: 64)
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: otherCA, available: true))
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: nil, available: true))
        try WriteBackSetting.set(false, at: url, config: cfg, available: true)
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: cfg, available: true))
        try Data("{garbage".utf8).write(to: url)
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: cfg, available: true))
    }

    func testWriteBackCannotBeEnabledInThisRelease() throws {
        // Write-back is hard-off in every build and instance. Even a consent file written by a build where
        // the gate was open is ignored, and turning the switch on is refused.
        XCTAssertFalse(WriteBackSetting.availableInThisRelease)
        let url = tmp.appendingPathComponent("write-back.json")
        let cfg = ConnectorConfig(hubURL: URL(string: "https://192.0.2.1:8640")!, caSHA256: String(repeating: "c", count: 64),
                                  clientID: "client-a")
        XCTAssertThrowsError(try WriteBackSetting.set(true, at: url, config: cfg)) {
            XCTAssertEqual($0 as? WriteBackError, .disabledInThisRelease)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
        try WriteBackSetting.set(true, at: url, config: cfg, available: true)   // a stored "on" from elsewhere
        XCTAssertFalse(WriteBackSetting.isEnabled(at: url, config: cfg))         // ... is ignored by this release
        XCTAssertNoThrow(try WriteBackSetting.set(false, at: url, config: cfg))  // turning it off always works
        // No provider can declare a write action, and the host refuses any action that is not a declared read.
        let host = ModuleHost([])
        XCTAssertThrowsError(try host.route(ModuleTask(taskId: String(repeating: "b", count: 32), module: "library",
                                                       action: "set_favorite")))
    }

    // MARK: Journal

    func testJournalAppendsAChainAndReopens() async throws {
        let url = tmp.appendingPathComponent("j.jsonl")
        let j = try Journal(url: url)
        let e1 = try await j.append(action: "import", phase: "intent", ref: "job1", detail: ["upload_id": "u1"])
        let e2 = try await j.append(action: "import", phase: "outcome", ref: "job1", assetIds: [aid], outcome: "ok")
        XCTAssertEqual(e1.seq, 1)
        XCTAssertEqual(e1.prev, Journal.genesis)
        XCTAssertEqual(e2.seq, 2)
        XCTAssertNotEqual(e2.prev, Journal.genesis)
        let (n, _) = try Journal.verify(url: url)
        XCTAssertEqual(n, 2)
        let mode = try FileManager.default.attributesOfItem(atPath: url.path)[.posixPermissions] as? Int
        XCTAssertEqual(mode, 0o600)
        // A new process continues the same chain.
        let j2 = try Journal(url: url)
        let count = await j2.count
        XCTAssertEqual(count, 2)
        let e3 = try await j2.append(action: "import", phase: "intent", ref: "job2")
        XCTAssertEqual(e3.seq, 3)
        XCTAssertEqual(try Journal.verify(url: url).0, 3)
        let text = try String(contentsOf: url, encoding: .utf8)
        XCTAssertEqual(text.split(separator: "\n").count, 3)
        XCTAssertTrue(text.contains("\"asset_ids\""))
    }

    func testJournalDetectsTampering() async throws {
        let url = tmp.appendingPathComponent("j.jsonl")
        let j = try Journal(url: url)
        for i in 1...3 { try await j.append(action: "import", phase: "intent", ref: "job\(i)") }
        let original = try Data(contentsOf: url)
        var lines = String(decoding: original, as: UTF8.self).split(separator: "\n").map(String.init)

        // An edited line breaks the chain at the next line.
        var edited = lines; edited[0] = edited[0].replacingOccurrences(of: "job1", with: "jobX")
        try (edited.joined(separator: "\n") + "\n").write(to: url, atomically: true, encoding: .utf8)
        XCTAssertThrowsError(try Journal.verify(url: url)) { XCTAssertEqual($0 as? JournalError, .broken(line: 2)) }
        XCTAssertThrowsError(try Journal(url: url))        // fail closed: nothing that needs the journal can run

        // A deleted line.
        lines.remove(at: 1)
        try (lines.joined(separator: "\n") + "\n").write(to: url, atomically: true, encoding: .utf8)
        XCTAssertThrowsError(try Journal.verify(url: url)) { XCTAssertEqual($0 as? JournalError, .broken(line: 2)) }

        // A torn last write.
        try original.dropLast().write(to: url)
        XCTAssertThrowsError(try Journal.verify(url: url)) { XCTAssertEqual($0 as? JournalError, .broken(line: 3)) }

        try original.write(to: url)
        XCTAssertEqual(try Journal.verify(url: url).0, 3)
    }

    func testJournalRefusesSymlinks() throws {
        let target = tmp.appendingPathComponent("elsewhere")
        try Data().write(to: target)
        let link = tmp.appendingPathComponent("link.jsonl")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: target)
        XCTAssertThrowsError(try Journal(url: link)) { XCTAssertEqual($0 as? JournalError, .unsafePath) }
        XCTAssertEqual(Journal.genesis.count, 64)
        XCTAssertEqual(try Journal.verify(url: tmp.appendingPathComponent("missing")).0, 0)
    }
}
