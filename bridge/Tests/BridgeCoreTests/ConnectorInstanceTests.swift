// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
@testable import BridgeCore

/// A second connector instance (the beta hub's) must share nothing with the production connector: not the state
/// directory, not the Keychain item, and an app bundle that declares an instance can only run that instance.
/// Pure logic only: these tests never select an instance for the test process, never touch the Keychain and never read
/// or write the real Application Support directory.
final class ConnectorInstanceTests: XCTestCase {
    let base = URL(fileURLWithPath: "/tmp/cb-instance-test/CloudBridge", isDirectory: true)

    func testDefaultInstanceKeepsTheProductionLocations() {
        XCTAssertEqual(ConnectorInstance.directory(base: base, name: nil), base)
        XCTAssertEqual(ConnectorInstance.keychainAccount(name: nil), "hub-token")
    }

    func testNamedInstanceIsSeparate() {
        let beta = ConnectorInstance.directory(base: base, name: "beta")
        XCTAssertEqual(beta.path, "/tmp/cb-instance-test/CloudBridge/instances/beta")
        XCTAssertNotEqual(beta, base)
        XCTAssertFalse(base.path.hasPrefix(beta.path))
        XCTAssertEqual(ConnectorInstance.keychainAccount(name: "beta"), "hub-token.beta")
        XCTAssertNotEqual(ConnectorInstance.keychainAccount(name: "beta"), ConnectorInstance.keychainAccount(name: nil))
        // Every per-instance file hangs off the directory, so pairing, ledger, journal and switches are all separate.
        for file in ["connector.json", "hub-ca.der", "import-ledger.json", "photos-journal.jsonl", "write-back.json",
                     "modules.json", "private-gallery.json", "visibility-generation"] {
            XCTAssertNotEqual(beta.appendingPathComponent(file), base.appendingPathComponent(file))
        }
    }

    func testNamesAreValidated() {
        for ok in ["beta", "b", "beta-2", "staging01"] { XCTAssertTrue(ConnectorInstance.isValid(ok), ok) }
        for bad in ["", "default", "Beta", "1beta", "-beta", "beta/../x", "../beta", "be ta", "beta.", "beta\n", "beta\r\n", "\nbeta", "bétа", String(repeating: "a", count: 17)] {
            XCTAssertFalse(ConnectorInstance.isValid(bad), bad)
        }
    }

    func testResolutionPrefersTheFlagAndAnAppBundleRunsOnlyItsOwnInstance() throws {
        XCTAssertNil(try ConnectorInstance.resolve(flag: nil, environment: nil, bundle: nil))
        XCTAssertEqual(try ConnectorInstance.resolve(flag: "beta", environment: nil, bundle: nil), "beta")
        XCTAssertEqual(try ConnectorInstance.resolve(flag: nil, environment: "beta", bundle: nil), "beta")
        XCTAssertEqual(try ConnectorInstance.resolve(flag: "beta", environment: "other", bundle: nil), "beta")
        // The beta app bundle (CBConnectorInstance=beta) launched without arguments runs the beta instance ...
        XCTAssertEqual(try ConnectorInstance.resolve(flag: nil, environment: nil, bundle: "beta"), "beta")
        XCTAssertEqual(try ConnectorInstance.resolve(flag: "beta", environment: nil, bundle: "beta"), "beta")
        // ... and can never be pointed at another instance.
        XCTAssertThrowsError(try ConnectorInstance.resolve(flag: "prod", environment: nil, bundle: "beta")) {
            XCTAssertEqual($0 as? ConnectorInstanceError, .conflictsWithApp)
        }
        XCTAssertThrowsError(try ConnectorInstance.resolve(flag: nil, environment: "other", bundle: "beta"))
        XCTAssertThrowsError(try ConnectorInstance.resolve(flag: "../x", environment: nil, bundle: nil)) {
            XCTAssertEqual($0 as? ConnectorInstanceError, .invalidName)
        }
        XCTAssertThrowsError(try ConnectorInstance.resolve(flag: nil, environment: nil, bundle: "Bad Name"))
    }

    func testFlagIsExtractedFromAnyPosition() throws {
        var a = ["--instance", "beta", "run"]
        XCTAssertEqual(try ConnectorInstance.extractFlag(&a), "beta")
        XCTAssertEqual(a, ["run"])
        var b = ["pair", "cloudbridge://pair?x", "--instance=beta", "--name", "Mac"]
        XCTAssertEqual(try ConnectorInstance.extractFlag(&b), "beta")
        XCTAssertEqual(b, ["pair", "cloudbridge://pair?x", "--name", "Mac"])
        var c = ["status"]
        XCTAssertNil(try ConnectorInstance.extractFlag(&c))
        XCTAssertEqual(c, ["status"])
        var d = ["run", "--instance"]
        XCTAssertThrowsError(try ConnectorInstance.extractFlag(&d))
    }

    func testErrorsAreShortCategories() {
        XCTAssertEqual(Connector.errorKey(ConnectorInstanceError.conflictsWithApp), "instance_conflicts_with_app_bundle")
        XCTAssertEqual(Connector.errorKey(WriteBackError.disabledInThisRelease), "write_back_disabled_in_this_release")
    }
}
