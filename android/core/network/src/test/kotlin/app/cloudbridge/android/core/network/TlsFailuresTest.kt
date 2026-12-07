// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class TlsFailuresTest {
    @Test
    fun directTlsFailure() {
        val e = SSLHandshakeException("PKIX path building failed")
        assertSame(e, e.findTlsFailure())
    }

    @Test
    fun tlsFailureSuppressedBehindRefusedFallbackAddress() {
        // What OkHttp throws when the pinned handshake fails on 127.0.0.1 and ::1 then refuses the connection.
        val tls = SSLPeerUnverifiedException("Hostname localhost not verified")
        val refused = ConnectException("Failed to connect to localhost/[0:0:0:0:0:0:0:1]:443").apply { addSuppressed(tls) }
        assertSame(tls, refused.findTlsFailure())
    }

    @Test
    fun certificateFailureAsCause() {
        val pin = CaPinMismatchException("Hub CA does not match the fingerprint received at pairing")
        val wrapped = IOException("handshake", SSLHandshakeException("bad cert").apply { initCause(pin) })
        assertSame(wrapped.cause, wrapped.findTlsFailure())
        assertSame(pin, IOException("x", pin).findTlsFailure())
        assertSame(pin, IOException(CertificateException("y", pin)).findTlsFailure()?.cause)
    }

    @Test
    fun plainNetworkFailureIsNotTls() {
        assertNull(ConnectException("Connection refused").findTlsFailure())
        assertNull(IOException("reset", ConnectException("refused")).findTlsFailure())
    }

    @Test
    fun cyclicSuppressionTerminates() {
        val a = IOException("a")
        val b = IOException("b")
        a.addSuppressed(b)
        b.addSuppressed(a)
        assertNull(a.findTlsFailure())
    }
}
