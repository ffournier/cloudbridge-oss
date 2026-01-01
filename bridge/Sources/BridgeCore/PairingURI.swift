// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation

/// `cloudbridge://pair?v=1&host=192.0.2.10&port=8640&code=XXXXXXXXXX&ca=<sha256 hex of CA DER>`
public struct PairingURI: Equatable {
    public let host: String
    public let port: Int
    public let code: String
    public let caSHA256: String

    public enum ParseError: Error, Equatable { case scheme, missing(String), invalid(String) }

    public init(host: String, port: Int, code: String, caSHA256: String) {
        self.host = host; self.port = port; self.code = code; self.caSHA256 = caSHA256
    }

    public static func parse(_ text: String) throws -> PairingURI {
        guard let c = URLComponents(string: text.trimmingCharacters(in: .whitespacesAndNewlines)),
              c.scheme == "cloudbridge", c.host == "pair" else { throw ParseError.scheme }
        var q: [String: String] = [:]
        for item in c.queryItems ?? [] { q[item.name] = item.value }
        guard q["v"] == "1" else { throw ParseError.invalid("v") }
        guard let host = q["host"], !host.isEmpty else { throw ParseError.missing("host") }
        guard host.range(of: #"^[A-Za-z0-9.\-:]+$"#, options: .regularExpression) != nil else { throw ParseError.invalid("host") }
        guard let portText = q["port"], let port = Int(portText), (1...65535).contains(port) else { throw ParseError.invalid("port") }
        guard let code = q["code"], code.range(of: #"^[0-9A-HJKMNP-TV-Z]{10}$"#, options: .regularExpression) != nil else { throw ParseError.invalid("code") }
        guard let ca = q["ca"]?.lowercased(), ca.range(of: #"^[0-9a-f]{64}$"#, options: .regularExpression) != nil else { throw ParseError.invalid("ca") }
        return PairingURI(host: host, port: port, code: code, caSHA256: ca)
    }

    public var baseURL: URL { URL(string: "https://\(host):\(port)")! }
}
