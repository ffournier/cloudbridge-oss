// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder

/** Everything a device needs to pair: where the hub is, the one-time code and the pinned CA fingerprint. */
data class PairingInfo(
    val host: String,
    val port: Int,
    val code: String,
    /** Lowercase hex SHA-256 of the CA certificate DER (64 chars). */
    val caFingerprint: String,
) {
    val scope: HostScope get() = HostClassifier.classify(host)

    /** What `cloudbridge-hub pair` prints for the user to compare: the last 8 hex characters. */
    val fingerprintSuffix: String get() = caFingerprint.takeLast(8)

    fun suffixMatches(typed: String): Boolean =
        PairingUriParser.normalizeFingerprint(typed) == fingerprintSuffix

    override fun toString(): String = "PairingInfo(host=$host, port=$port, code=<redacted>, ca=$caFingerprint)"
}

sealed class PairingParseError(val userMessage: String) {
    data object NotAPairingLink : PairingParseError("This is not a CloudBridge pairing code.")
    data object UnsupportedVersion : PairingParseError("This pairing code needs a newer version of the app.")
    data object DuplicateParameter : PairingParseError("The pairing code is malformed (repeated field).")
    data object InvalidHost : PairingParseError("The hub address is not valid.")
    data object InvalidPort : PairingParseError("The hub port must be a number between 1 and 65535.")
    data object InvalidCode : PairingParseError("The one-time code must be 10 characters (letters and digits).")
    data object InvalidFingerprint : PairingParseError("The CA fingerprint must be 64 hexadecimal characters.")
}

class PairingParseException(val error: PairingParseError) : Exception(error.userMessage)

/**
 * Parses `cloudbridge://pair?v=1&host=192.0.2.10&port=8640&code=<code>&ca=<sha256-hex>` (docs/api-reference.md §1).
 * Pure JVM so it can be unit tested without Android.
 */
object PairingUriParser {
    const val SCHEME = "cloudbridge"
    const val PAIR_HOST = "pair"
    const val DEFAULT_PORT = 8640

    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")
    private val HOSTNAME = Regex("""^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$""")
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    fun parse(raw: String): Result<PairingInfo> = runCatching { parseOrThrow(raw) }

    fun parseOrThrow(raw: String): PairingInfo {
        val text = raw.trim()
        val uri = try {
            URI(text)
        } catch (_: URISyntaxException) {
            throw PairingParseException(PairingParseError.NotAPairingLink)
        }
        if (!SCHEME.equals(uri.scheme, ignoreCase = true) || !PAIR_HOST.equals(uri.host ?: uri.authority, ignoreCase = true)) {
            throw PairingParseException(PairingParseError.NotAPairingLink)
        }
        val query = uri.rawQuery ?: throw PairingParseException(PairingParseError.NotAPairingLink)
        val params = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val idx = part.indexOf('=')
            val key = decode(if (idx < 0) part else part.substring(0, idx))
            val value = decode(if (idx < 0) "" else part.substring(idx + 1))
            if (params.put(key, value) != null) throw PairingParseException(PairingParseError.DuplicateParameter)
        }
        if (params["v"] != "1") throw PairingParseException(PairingParseError.UnsupportedVersion)
        return validate(
            host = params["host"].orEmpty(),
            port = params["port"].orEmpty(),
            code = params["code"].orEmpty(),
            ca = params["ca"].orEmpty(),
        )
    }

    /** Validates values typed by hand in the manual pairing form. */
    fun fromManual(host: String, port: String, code: String, ca: String): Result<PairingInfo> =
        runCatching { validate(host, port.ifBlank { DEFAULT_PORT.toString() }, code, ca) }

    fun normalizeCode(code: String): String =
        code.uppercase().filterNot { it == '-' || it.isWhitespace() }

    fun normalizeFingerprint(ca: String): String =
        ca.lowercase().filterNot { it == ':' || it.isWhitespace() }

    private fun validate(host: String, port: String, code: String, ca: String): PairingInfo {
        var h = host.trim()
        val ipv6 = HostClassifier.isIpv6Literal(h)
        if (ipv6) {
            h = h.removePrefix("[").removeSuffix("]")
            if (HostClassifier.literalAddress(h) == null) throw PairingParseException(PairingParseError.InvalidHost)
        } else if (!(IPV4.matches(h) || (HOSTNAME.matches(h) && !h.all { it.isDigit() || it == '.' }))) {
            throw PairingParseException(PairingParseError.InvalidHost)
        }
        val p = port.trim().toIntOrNull()
        if (p == null || p !in 1..65535) throw PairingParseException(PairingParseError.InvalidPort)
        val c = normalizeCode(code)
        if (c.length != 10 || c.any { it !in CROCKFORD }) throw PairingParseException(PairingParseError.InvalidCode)
        val f = normalizeFingerprint(ca)
        if (!HEX64.matches(f)) throw PairingParseException(PairingParseError.InvalidFingerprint)
        return PairingInfo(host = h, port = p, code = c, caFingerprint = f)
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, Charsets.UTF_8.name())
    } catch (_: IllegalArgumentException) {
        throw PairingParseException(PairingParseError.NotAPairingLink)
    }
}
