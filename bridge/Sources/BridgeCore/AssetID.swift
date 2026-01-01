// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

import Foundation
import CryptoKit

/// Opaque identifiers sent to the hub. PhotoKit local identifiers never leave the Mac.
public enum AssetID {
    private static let alphabet = Array("abcdefghijklmnopqrstuvwxyz234567")

    /// base32 (RFC 4648, lowercase, unpadded) of SHA-256(namespace + value), first 26 characters (130 bits).
    public static func make(_ localIdentifier: String, namespace: String = "asset:") -> String {
        let digest = Array(SHA256.hash(data: Data((namespace + localIdentifier).utf8)))
        var out = ""
        var buffer = 0, bits = 0
        for byte in digest {
            buffer = (buffer << 8) | Int(byte)
            bits += 8
            while bits >= 5 {
                out.append(alphabet[(buffer >> (bits - 5)) & 31])
                bits -= 5
                if out.count == 26 { return out }
            }
        }
        return out
    }

    public static func album(_ localIdentifier: String) -> String { make(localIdentifier, namespace: "album:") }
}
