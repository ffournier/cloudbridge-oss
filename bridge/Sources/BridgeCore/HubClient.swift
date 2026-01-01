// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import Security
import CryptoKit

public enum HubError: Error, CustomStringConvertible {
    case http(Int, String)
    case caFingerprintMismatch
    case badCertificate
    case transport(String)
    public var description: String {
        switch self {
        case .http(let s, let m): return "HTTP \(s): \(m)"
        case .caFingerprintMismatch: return "Hub CA fingerprint does not match the pairing code"
        case .badCertificate: return "Hub CA certificate could not be parsed"
        case .transport(let m): return "Transport error: \(m)"
        }
    }
}

/// TLS trust: either pinned to one CA certificate (normal), or "fetch-only" for downloading the public CA PEM before
/// pairing. In fetch-only mode nothing secret is sent and the result is verified against the pinned fingerprint.
///
/// `expectedHost` is the hub's real address from the pairing. It is the identity the certificate must carry even when
/// the connection physically goes through the loopback `DirectRelay` (docs/NETWORKING.md), so the check is never
/// weaker than on the direct route: pinned CA as the only anchor, and the SSL policy for the real hub address.
final class TrustDelegate: NSObject, URLSessionDelegate, @unchecked Sendable {
    private let anchor: SecCertificate?
    private let expectedHost: String?
    init(anchor: SecCertificate?, expectedHost: String? = nil) {
        self.anchor = anchor
        self.expectedHost = expectedHost
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust else {
            completionHandler(.performDefaultHandling, nil); return
        }
        guard let anchor else {
            // Fetch-only bootstrap: used exclusively for GET /api/v1/ca, whose body is verified by fingerprint.
            completionHandler(.useCredential, URLCredential(trust: trust)); return
        }
        if Self.evaluate(trust, anchor: anchor, host: expectedHost ?? challenge.protectionSpace.host) {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    /// The pinned check: SSL policy for `host` (an IP literal must be in the certificate's IP SANs), the pinned CA as
    /// the only anchor, no system roots. Tested with generated certificates in `TrustEvaluationTests`.
    static func evaluate(_ trust: SecTrust, anchor: SecCertificate, host: String) -> Bool {
        SecTrustSetPolicies(trust, SecPolicyCreateSSL(true, host as CFString))
        SecTrustSetAnchorCertificates(trust, [anchor] as CFArray)
        SecTrustSetAnchorCertificatesOnly(trust, true)
        SecTrustSetNetworkFetchAllowed(trust, false)
        var error: CFError?
        return SecTrustEvaluateWithError(trust, &error)
    }
}

public enum CertificateUtil {
    public static func derFromPEM(_ pem: String) -> Data? {
        let body = pem.components(separatedBy: .newlines)
            .filter { !$0.hasPrefix("-----") && !$0.isEmpty }
            .joined()
        return Data(base64Encoded: body)
    }
    public static func sha256Hex(_ der: Data) -> String { SHA256Hex.of(der) }
    public static func certificate(_ der: Data) -> SecCertificate? { SecCertificateCreateWithData(nil, der as CFData) }
}

public final class HubClient: @unchecked Sendable {
    public let baseURL: URL
    private let token: String?
    private let session: URLSession
    private let longPollSession: URLSession
    /// Network path selection (docs/NETWORKING.md). nil = always the default route (pairing, tests).
    private let router: HubRouter?

    public init(baseURL: URL, caDER: Data, token: String?, router: HubRouter? = nil) throws {
        guard let cert = CertificateUtil.certificate(caDER) else { throw HubError.badCertificate }
        self.baseURL = baseURL
        self.token = token
        self.router = router
        let delegate = TrustDelegate(anchor: cert, expectedHost: baseURL.host)
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 6 * 3600
        cfg.httpMaximumConnectionsPerHost = 6
        cfg.tlsMinimumSupportedProtocolVersion = .TLSv12
        session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
        let lp = URLSessionConfiguration.ephemeral
        lp.timeoutIntervalForRequest = 45
        lp.tlsMinimumSupportedProtocolVersion = .TLSv12
        longPollSession = URLSession(configuration: lp, delegate: delegate, delegateQueue: nil)
        router?.onRouteChange { [weak self] in
            // Future requests open new connections on the new path; idle ones on the old path are dropped.
            self?.session.flush {}
            self?.longPollSession.flush {}
        }
    }

    /// Runs one request; a transport failure (timeout, refused, lost) asks the router to re-probe the paths.
    private func tracked<T>(_ op: () async throws -> T) async throws -> T {
        do { return try await op() }
        catch { router?.reportTransportFailure(error); throw error }
    }

    /// Downloads the hub CA and checks it against the fingerprint from the pairing QR. Returns the DER bytes.
    public static func fetchPinnedCA(baseURL: URL, expectedSHA256: String) async throws -> Data {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        let s = URLSession(configuration: cfg, delegate: TrustDelegate(anchor: nil), delegateQueue: nil)
        defer { s.invalidateAndCancel() }
        let (data, resp) = try await s.data(from: baseURL.appendingPathComponent("api/v1/ca"))
        guard (resp as? HTTPURLResponse)?.statusCode == 200,
              let der = CertificateUtil.derFromPEM(String(decoding: data, as: UTF8.self)) else { throw HubError.badCertificate }
        guard CertificateUtil.sha256Hex(der) == expectedSHA256.lowercased() else { throw HubError.caFingerprintMismatch }
        return der
    }

    func request(_ path: String, method: String = "GET", query: [URLQueryItem] = [], timeout: TimeInterval? = nil) -> URLRequest {
        let base = router?.effectiveBaseURL ?? baseURL
        var c = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false)!
        if !query.isEmpty { c.queryItems = query }
        var r = URLRequest(url: c.url!)
        r.httpMethod = method
        if let token { r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let timeout { r.timeoutInterval = timeout }
        return r
    }

    static func check(_ data: Data, _ resp: URLResponse) throws -> HTTPURLResponse {
        guard let http = resp as? HTTPURLResponse else { throw HubError.transport("no HTTP response") }
        guard (200..<300).contains(http.statusCode) else {
            throw HubError.http(http.statusCode, String(decoding: data.prefix(300), as: UTF8.self))
        }
        return http
    }

    public func json<T: Decodable>(_ type: T.Type, _ path: String, method: String = "GET", query: [URLQueryItem] = [],
                                   body: (any Encodable)? = nil, longPoll: Bool = false) async throws -> T {
        var r = request(path, method: method, query: query, timeout: longPoll ? 45 : nil)
        if let body {
            r.httpBody = try JSONEncoder.hub.encode(AnyEncodable(body))
            r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let s = longPoll ? longPollSession : session
        let (data, resp) = try await tracked { try await s.data(for: r) }
        _ = try Self.check(data, resp)
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        return try decoder.decode(T.self, from: data)
    }

    public func put(_ path: String, data body: Data, contentType: String, headers: [String: String] = [:]) async throws {
        var r = request(path, method: "PUT")
        r.setValue(contentType, forHTTPHeaderField: "Content-Type")
        for (k, v) in headers { r.setValue(v, forHTTPHeaderField: k) }
        let (data, resp) = try await tracked { try await session.upload(for: r, from: body) }
        _ = try Self.check(data, resp)
    }

    public func putFile(_ path: String, file: URL, contentType: String, headers: [String: String] = [:]) async throws {
        var r = request(path, method: "PUT")
        r.setValue(contentType, forHTTPHeaderField: "Content-Type")
        for (k, v) in headers { r.setValue(v, forHTTPHeaderField: k) }
        let (data, resp) = try await tracked { try await session.upload(for: r, fromFile: file) }
        _ = try Self.check(data, resp)
    }

    /// Downloads to a private temporary file owned by the caller.
    public func download(_ path: String, into dir: URL) async throws -> (URL, HTTPURLResponse) {
        let r = request(path)
        let (tmp, resp) = try await tracked { try await session.download(for: r) }
        let http = try Self.check(Data(), resp)
        let dest = dir.appendingPathComponent(UUID().uuidString)
        try FileManager.default.moveItem(at: tmp, to: dest)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
        return (dest, http)
    }
}

struct AnyEncodable: Encodable {
    let value: any Encodable
    init(_ value: any Encodable) { self.value = value }
    func encode(to encoder: Encoder) throws { try value.encode(to: encoder) }
}

extension JSONEncoder {
    static var hub: JSONEncoder {
        let e = JSONEncoder()
        e.keyEncodingStrategy = .convertToSnakeCase
        return e
    }
}
