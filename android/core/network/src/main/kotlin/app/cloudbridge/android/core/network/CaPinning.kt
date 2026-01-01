// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class CaPinMismatchException(message: String) : CertificateException(message)

/**
 * CA pinning (docs/api-reference.md "TLS"): the client trusts exactly one root, the CloudBridge CA whose SHA-256 (DER)
 * fingerprint was received out of band at pairing. There is no fallback to the system trust store and hostname
 * verification stays on (the hub certificate carries the hub's LAN address as an IP SAN).
 */
object CaPinning {

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Constant-time comparison of two hex fingerprints (normalized to lowercase, no separators). */
    fun fingerprintMatches(der: ByteArray, expectedHex: String): Boolean {
        val actual = sha256Hex(der).toByteArray(Charsets.US_ASCII)
        val expected = PairingUriParser.normalizeFingerprint(expectedHex).toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(actual, expected)
    }

    /** Throws [CaPinMismatchException] unless the DER matches the pinned fingerprint. */
    fun requireFingerprint(der: ByteArray, expectedHex: String) {
        if (!fingerprintMatches(der, expectedHex)) {
            throw CaPinMismatchException("Hub CA does not match the fingerprint received at pairing")
        }
    }

    /** Extracts the first CERTIFICATE block of a PEM document as DER bytes. */
    fun pemToDer(pem: String): ByteArray {
        val begin = "-----BEGIN CERTIFICATE-----"
        val end = "-----END CERTIFICATE-----"
        val start = pem.indexOf(begin)
        val stop = pem.indexOf(end, startIndex = if (start < 0) 0 else start)
        if (start < 0 || stop < 0) throw CertificateException("No certificate in PEM")
        val body = pem.substring(start + begin.length, stop).filterNot { it.isWhitespace() }
        return try {
            Base64.getDecoder().decode(body)
        } catch (e: IllegalArgumentException) {
            throw CertificateException("Malformed PEM", e)
        }
    }

    fun parseCertificate(der: ByteArray): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate

    /**
     * A platform PKIX trust manager whose only anchor is the pinned CA. The fingerprint is checked first, so a
     * stored CA that was tampered with on disk is rejected too.
     */
    fun pinnedTrustManager(caDer: ByteArray, expectedHex: String): X509TrustManager {
        requireFingerprint(caDer, expectedHex)
        val ca = parseCertificate(caDer)
        if (ca.basicConstraints < 0) throw CertificateException("Pinned certificate is not a CA")
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("cloudbridge-ca", ca)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(keyStore)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().single()
    }

    fun sslContextFor(trustManager: X509TrustManager): SSLContext =
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }

    fun pemFromDer(der: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }
}
