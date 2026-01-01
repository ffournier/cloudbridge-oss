// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
import Security
@testable import BridgeCore

/// The pinned trust check used on both routes (security review M4). Throwaway certificates are generated in a
/// temporary directory with the system `openssl` for each run: no real keys, nothing kept.
final class TrustEvaluationTests: XCTestCase {
    private var dir: URL!

    override func setUpWithError() throws {
        guard FileManager.default.isExecutableFile(atPath: "/usr/bin/openssl") else {
            throw XCTSkip("/usr/bin/openssl not available")
        }
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("cb-trust-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        if let dir { try? FileManager.default.removeItem(at: dir) }
    }

    @discardableResult
    private func openssl(_ args: [String]) throws -> Int32 {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/openssl")
        p.arguments = args
        p.currentDirectoryURL = dir
        p.standardOutput = FileHandle.nullDevice
        p.standardError = FileHandle.nullDevice
        try p.run()
        p.waitUntilExit()
        XCTAssertEqual(p.terminationStatus, 0, "openssl \(args.first ?? "")")
        return p.terminationStatus
    }

    private func path(_ name: String) -> String { dir.appendingPathComponent(name).path }

    private func makeCA(_ name: String) throws {
        // RSA 2048: LibreSSL's EC keys use explicit curve parameters, which Security.framework rejects.
        try openssl(["req", "-x509", "-newkey", "rsa:2048", "-nodes",
                     "-keyout", path("\(name).key"), "-out", path("\(name).pem"), "-days", "30", "-subj", "/CN=\(name)",
                     "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign"])
    }

    private func makeLeaf(_ name: String, signedBy ca: String, san: String) throws {
        try openssl(["req", "-newkey", "rsa:2048", "-nodes",
                     "-keyout", path("\(name).key"), "-out", path("\(name).csr"), "-subj", "/CN=hub"])
        let ext = "basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=\(san)\n"
        try Data(ext.utf8).write(to: dir.appendingPathComponent("\(name).cnf"))
        try openssl(["x509", "-req", "-in", path("\(name).csr"), "-CA", path("\(ca).pem"), "-CAkey", path("\(ca).key"),
                     "-set_serial", String(Int.random(in: 1000...999_999)), "-out", path("\(name).pem"), "-days", "30",
                     "-sha256", "-extfile", path("\(name).cnf")])
    }

    private func cert(_ name: String) throws -> SecCertificate {
        let pem = try String(contentsOfFile: path("\(name).pem"), encoding: .utf8)
        let der = try XCTUnwrap(CertificateUtil.derFromPEM(pem))
        return try XCTUnwrap(CertificateUtil.certificate(der))
    }

    private func trusts(leaf: String, anchor: String, host: String) throws -> Bool {
        var trust: SecTrust?
        XCTAssertEqual(SecTrustCreateWithCertificates([try cert(leaf)] as CFArray, SecPolicyCreateBasicX509(), &trust), errSecSuccess)
        return TrustDelegate.evaluate(try XCTUnwrap(trust), anchor: try cert(anchor), host: host)
    }

    func testHubCertificateWithTheHubIPIsAccepted() throws {
        try makeCA("ca")
        try makeLeaf("hub", signedBy: "ca", san: "IP:10.0.0.10")
        XCTAssertTrue(try trusts(leaf: "hub", anchor: "ca", host: "10.0.0.10"))
    }

    func testPinnedCACertificateForLoopbackOnlyIsRejectedForTheHubAddress() throws {
        // What a local process could present through the relay: signed by the pinned CA, but not for 10.0.0.10.
        try makeCA("ca")
        try makeLeaf("loop", signedBy: "ca", san: "IP:127.0.0.1")
        XCTAssertFalse(try trusts(leaf: "loop", anchor: "ca", host: "10.0.0.10"))
    }

    func testPinnedCACertificateForAnotherIPIsRejected() throws {
        try makeCA("ca")
        try makeLeaf("other", signedBy: "ca", san: "IP:10.0.0.11")
        XCTAssertFalse(try trusts(leaf: "other", anchor: "ca", host: "10.0.0.10"))
    }

    func testCertificateFromAnUntrustedCAIsRejected() throws {
        // A foreign host at the same address on another network, with its own CA.
        try makeCA("ca")
        try makeCA("evil")
        try makeLeaf("foreign", signedBy: "evil", san: "IP:10.0.0.10")
        XCTAssertFalse(try trusts(leaf: "foreign", anchor: "ca", host: "10.0.0.10"))
    }

    func testRelayConnectionStillChecksTheRealHubAddress() throws {
        // Through the relay URLSession connects to 127.0.0.1, but the expected identity stays 10.0.0.10: a hub
        // certificate is accepted for the hub address and a loopback-only one is not accepted in its place.
        try makeCA("ca")
        try makeLeaf("hub", signedBy: "ca", san: "IP:10.0.0.10")
        XCTAssertFalse(try trusts(leaf: "hub", anchor: "ca", host: "127.0.0.1"),
                       "the protection-space host (127.0.0.1) would not match; HubClient always passes the hub address")
    }
}
