// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
@testable import BridgeCore

final class ConnectorUnitTests: XCTestCase {
    func testAssetIDIsStableOpaqueAndNamespaced() {
        let a = AssetID.make("ABC/L0/001")
        XCTAssertEqual(a.count, 26)
        XCTAssertEqual(a, AssetID.make("ABC/L0/001"))
        XCTAssertNotEqual(a, AssetID.make("ABC/L0/002"))
        XCTAssertNotEqual(a, AssetID.album("ABC/L0/001"))
        XCTAssertTrue(a.allSatisfy { "abcdefghijklmnopqrstuvwxyz234567".contains($0) })
        XCTAssertFalse(a.contains("L0"))
    }

    func testPairingURIParsesValid() throws {
        let ca = String(repeating: "ab", count: 32)
        let p = try PairingURI.parse("cloudbridge://pair?v=1&host=10.0.0.10&port=8640&code=7K3M9QZT2W&ca=\(ca)")
        XCTAssertEqual(p, PairingURI(host: "10.0.0.10", port: 8640, code: "7K3M9QZT2W", caSHA256: ca))
        XCTAssertEqual(p.baseURL.absoluteString, "https://10.0.0.10:8640")
    }

    func testPairingURIRejectsBadInput() {
        let ca = String(repeating: "ab", count: 32)
        let bad = [
            "https://pair?v=1&host=h&port=1&code=7K3M9QZT2W&ca=\(ca)",          // scheme
            "cloudbridge://pair?v=2&host=h&port=1&code=7K3M9QZT2W&ca=\(ca)",    // version
            "cloudbridge://pair?v=1&host=h&port=0&code=7K3M9QZT2W&ca=\(ca)",    // port
            "cloudbridge://pair?v=1&host=h&port=1&code=SHORT&ca=\(ca)",         // code
            "cloudbridge://pair?v=1&host=h&port=1&code=7K3M9QZT2U&ca=\(ca)",    // U is not Crockford
            "cloudbridge://pair?v=1&host=h&port=1&code=7K3M9QZT2W&ca=1234",     // ca
            "cloudbridge://pair?v=1&host=h/../x&port=1&code=7K3M9QZT2W&ca=\(ca)", // host chars
        ]
        for s in bad { XCTAssertThrowsError(try PairingURI.parse(s), s) }
    }

    func testPEMToDER() {
        let der = Data([0x30, 0x03, 0x02, 0x01, 0x05])
        let pem = "-----BEGIN CERTIFICATE-----\n\(der.base64EncodedString())\n-----END CERTIFICATE-----\n"
        XCTAssertEqual(CertificateUtil.derFromPEM(pem), der)
    }

    func testContentDispositionFilenameIsSanitised() {
        XCTAssertEqual(Connector.filename(from: "attachment; filename=\"IMG_0001.HEIC\""), "IMG_0001.HEIC")
        XCTAssertEqual(Connector.filename(from: "attachment; filename=\"../../etc/passwd\""), "passwd")
        XCTAssertNil(Connector.filename(from: "attachment; filename=\".hidden\""))
        XCTAssertNil(Connector.filename(from: nil))
    }

    func testIndexBatchEncodesSnakeCase() throws {
        var b = IndexBatch()
        b.deletedIds = ["x"]; b.cursorToken = "t"
        b.albumMembers = ["abc234": ["id1"]]
        let json = String(decoding: try JSONEncoder.hub.encode(AnyEncodable(b)), as: UTF8.self)
        XCTAssertTrue(json.contains("\"deleted_ids\""))
        XCTAssertTrue(json.contains("\"cursor_token\""))
        XCTAssertTrue(json.contains("\"album_members\""))
        XCTAssertTrue(json.contains("\"abc234\""))
        XCTAssertTrue(json.contains("\"full_sync\""))
    }

    func testImportFileExtension() {
        XCTAssertEqual(Connector.fileExtension(mime: "image/jpeg", filename: nil), "jpeg")
        XCTAssertEqual(Connector.fileExtension(mime: "image/heic", filename: "x.HEIC"), "heic")
        XCTAssertEqual(Connector.fileExtension(mime: "video/mp4; codecs=avc1", filename: nil), "mp4")
        XCTAssertEqual(Connector.fileExtension(mime: "application/octet-stream", filename: "IMG_1.DNG"), "dng")
        XCTAssertEqual(Connector.fileExtension(mime: "", filename: "evil.sh/../x"), "bin")
        XCTAssertEqual(Connector.fileExtension(mime: "", filename: nil), "bin")
    }

    func testErrorKeyHasNoPaths() {
        let e = NSError(domain: "PHPhotosErrorDomain", code: 3302,
                        userInfo: [NSFilePathErrorKey: "/var/folders/secret/x.jpg"])
        XCTAssertEqual(Connector.errorKey(e), "PHPhotosErrorDomain#3302")
        XCTAssertEqual(Connector.errorKey(MediaError.hashMismatch), "sha256_mismatch")
    }

    func testPrivateIDsAreSeparatedFromAssetIDs() {
        let local = "ABC/L0/001"
        let p = PrivateGallery.privateID(local)
        XCTAssertEqual(p.count, 26)
        XCTAssertNotEqual(p, AssetID.make(local))
        XCTAssertNotEqual(p, AssetID.album(local))
        XCTAssertNotNil(p.range(of: "^[a-z2-7]{26}$", options: .regularExpression))
    }

    func testPrivateIDValidationRejectsJunk() {
        XCTAssertTrue(PrivateGallery.isValidID(String(repeating: "a", count: 26)))
        for bad in ["", "ABCDEFGHIJKLMNOPQRSTUVWXYZ", String(repeating: "a", count: 25), String(repeating: "a", count: 27),
                    "aaaaaaaaaaaaaaaaaaaaaaaaa1", "aaaaaaaaaaaaaaaaaaaaaaaaa/", "../aaaaaaaaaaaaaaaaaaaaaaa"] {
            XCTAssertFalse(PrivateGallery.isValidID(bad), bad)
        }
    }

    func testPrivateJobQueueDefaultsAreBounded() async {
        // Concurrency, queue length and wait are all bounded, and the wait ends well inside the hub relay timeout (30 s).
        let q = PrivateJobQueue()
        XCTAssertEqual(q.maxRunning, 4)
        XCTAssertEqual(q.maxWaiting, 32)
        XCTAssertLessThan(q.waitTimeout, 30)
        let idle = (await q.runningCount, await q.waitingCount)
        XCTAssertEqual(idle.0, 0); XCTAssertEqual(idle.1, 0)
    }

    func testInvalidPrivateIDNeverResolves() async {
        let r = await PrivateGallery(library: FakeHiddenLibrary(entries: []), allowlist: { [] })
            .resolve("../../etc", scope: .all)
        XCTAssertNil(r)
    }

    func testPrivateJobDecodes() throws {
        let json = #"{"jobs":[{"job_id":"j1","kind":"private.list","offset":0,"limit":200},{"job_id":"j2","kind":"private.thumb","private_id":"abcdefghijklmnopqrstuvwxyz"}]}"#
        let d = JSONDecoder(); d.keyDecodingStrategy = .convertFromSnakeCase
        let list = try d.decode(JobList.self, from: Data(json.utf8))
        XCTAssertEqual(list.jobs[0].limit, 200)
        XCTAssertEqual(list.jobs[1].privateId, "abcdefghijklmnopqrstuvwxyz")
    }

    func testFileSHA256() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try Data("abc".utf8).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        XCTAssertEqual(try MediaWorker.sha256(file: url), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    }

    func testCameraBackupImportAlbumHasTheDocumentedNeutralName() {
        XCTAssertEqual(MediaWorker.importAlbum, "CloudBridge Imports")
    }
}
