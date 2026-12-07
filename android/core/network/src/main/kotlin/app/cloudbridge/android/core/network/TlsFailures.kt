// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import java.security.cert.CertificateException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException

/**
 * The TLS or certificate failure behind this error, or null if there is none.
 *
 * A host name can resolve to several addresses (IPv4 and IPv6, for example). OkHttp tries them in turn (OkHttp 5 even
 * races them), and when every attempt fails it throws the LAST error and attaches the earlier ones as suppressed
 * exceptions. A rejected certificate or a failed pin on one address followed by "connection refused" on another
 * therefore surfaces as a [java.net.ConnectException]. A certificate failure must never be reported or retried as
 * "hub unreachable", so callers that classify errors look through the whole chain: the error itself, its causes and
 * everything suppressed along the way.
 */
fun Throwable.findTlsFailure(): Throwable? {
    val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
    fun walk(t: Throwable?): Throwable? {
        if (t == null || !seen.add(t)) return null
        if (t is SSLException || t is CertificateException) return t
        for (s in t.suppressed) walk(s)?.let { return it }
        return walk(t.cause)
    }
    return walk(this)
}
