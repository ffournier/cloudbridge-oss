// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import XCTest
@testable import BridgeCore

final class SyntheticImageTests: XCTestCase {
    func testJPEGIsValidAndDeterministicHashFormat() throws {
        let data = try SyntheticImage.makeJPEG(label: "unit test", width: 64, height: 48)
        XCTAssertEqual(Array(data.prefix(3)), [0xFF, 0xD8, 0xFF], "JPEG SOI marker")
        let hex = SHA256Hex.of(data)
        XCTAssertEqual(hex.count, 64)
        XCTAssertTrue(hex.allSatisfy { "0123456789abcdef".contains($0) })
    }

    func testSHA256KnownVector() {
        XCTAssertEqual(SHA256Hex.of(Data("abc".utf8)),
                       "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    }
}
