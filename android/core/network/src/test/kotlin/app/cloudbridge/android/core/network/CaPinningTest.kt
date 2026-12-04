// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.cert.CertificateException

class CaPinningTest {
    private val server = MockWebServer()

    private val hubCa = HeldCertificate.Builder().certificateAuthority(0).commonName("CloudBridge Test CA").build()
    private val otherCa = HeldCertificate.Builder().certificateAuthority(0).commonName("Some Other CA").build()
    private val hubFp = CaPinning.sha256Hex(hubCa.certificate.encoded)

    private fun leaf(signer: HeldCertificate, vararg sans: String = arrayOf("localhost", "127.0.0.1")) =
        HeldCertificate.Builder().commonName("hub").apply { sans.forEach { addSubjectAlternativeName(it) } }
            .signedBy(signer).build()

    private fun serve(leaf: HeldCertificate, includeCa: HeldCertificate? = null) {
        val builder = HandshakeCertificates.Builder()
        if (includeCa != null) builder.heldCertificate(leaf, includeCa.certificate) else builder.heldCertificate(leaf)
        server.useHttps(builder.build().sslSocketFactory(), false)
        server.start()
    }

    private fun endpoint() = HubEndpoint(server.hostName, server.port)

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun fingerprint_acceptsMatchingCa_rejectsOthers() {
        assertTrue(CaPinning.fingerprintMatches(hubCa.certificate.encoded, hubFp))
        assertTrue(CaPinning.fingerprintMatches(hubCa.certificate.encoded, hubFp.uppercase().chunked(2).joinToString(":")))
        assertFalse(CaPinning.fingerprintMatches(otherCa.certificate.encoded, hubFp))
        try {
            CaPinning.pinnedTrustManager(otherCa.certificate.encoded, hubFp)
            fail("Expected a pin mismatch")
        } catch (_: CaPinMismatchException) {
        }
    }

    @Test
    fun pemRoundTrip() {
        val der = CaPinning.pemToDer(hubCa.certificatePem())
        assertArrayEquals(hubCa.certificate.encoded, der)
        assertArrayEquals(der, CaPinning.pemToDer(CaPinning.pemFromDer(der)))
    }

    @Test(expected = CertificateException::class)
    fun pinnedTrustManager_rejectsLeafCertificateAsAnchor() {
        val leafCert = leaf(hubCa)
        CaPinning.pinnedTrustManager(leafCert.certificate.encoded, CaPinning.sha256Hex(leafCert.certificate.encoded))
    }

    @Test
    fun pinnedClient_connectsToHubSignedByPinnedCa() {
        serve(leaf(hubCa))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        val client = HubClientFactory.pinnedClient(endpoint(), hubCa.certificate.encoded, hubFp) { null }
        client.newCall(Request.Builder().url(server.url("/healthz")).build()).execute().use {
            assertEquals(200, it.code)
        }
    }

    @Test
    fun pinnedClient_rejectsServerSignedByAnotherCa() {
        serve(leaf(otherCa))
        server.enqueue(MockResponse().setBody("{}"))
        val client = HubClientFactory.pinnedClient(endpoint(), hubCa.certificate.encoded, hubFp) { null }
        // The trust decision itself: certificate path validation against the pinned CA failed.
        assertTlsRejected<CertificateException>("Handshake must fail for a certificate not issued by the pinned CA") {
            client.newCall(Request.Builder().url(server.url("/healthz")).build()).execute().close()
        }
    }

    @Test
    fun pinnedClient_keepsHostnameVerification() {
        serve(leaf(hubCa, "not-the-hub.example"))
        server.enqueue(MockResponse().setBody("{}"))
        val client = HubClientFactory.pinnedClient(endpoint(), hubCa.certificate.encoded, hubFp) { null }
        assertTlsRejected<javax.net.ssl.SSLPeerUnverifiedException>("Hostname mismatch must be rejected") {
            client.newCall(Request.Builder().url(server.url("/healthz")).build()).execute().close()
        }
    }

    /**
     * The call must fail BECAUSE TLS rejected the server: a TLS or certificate error must be in the error chain. When
     * "localhost" resolves to 127.0.0.1 and ::1, OkHttp can report the refused second address with the TLS failure
     * attached as suppressed (findTlsFailure). A success, or a failure without any TLS error, fails the test.
     */
    private inline fun <reified T : Throwable> assertTlsRejected(message: String, call: () -> Unit) {
        try {
            call()
            fail(message)
        } catch (e: java.io.IOException) {
            assertTrue("$message (got $e without a TLS failure)", e.findTlsFailure() != null)
            assertTrue("$message (expected ${T::class.java.simpleName} in $e)", chain(e).any { it is T })
        }
    }

    /** The error, its causes and its suppressed errors (what OkHttp attaches from other addresses). */
    private fun chain(e: Throwable): List<Throwable> {
        val out = mutableListOf<Throwable>()
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        fun walk(t: Throwable?) {
            if (t == null || !seen.add(t)) return
            out += t
            t.suppressed.forEach(::walk)
            walk(t.cause)
        }
        walk(e)
        return out
    }

    @Test
    fun bootstrap_leafOnlyChain_verifiesCaAndChain() = runTest {
        serve(leaf(hubCa))
        server.enqueue(MockResponse().setBody(hubCa.certificatePem()))
        val der = CaBootstrap.fetchVerifiedCa(endpoint().baseUrl, hubFp)
        assertArrayEquals(hubCa.certificate.encoded, der)
        val recorded = server.takeRequest()
        assertEquals("/api/v1/ca", recorded.path)
        assertNull("No credentials on the bootstrap request", recorded.getHeader("Authorization"))
    }

    @Test
    fun bootstrap_fullChain_verifiedDuringHandshake() = runTest {
        serve(leaf(hubCa), includeCa = hubCa)
        server.enqueue(MockResponse().setBody(hubCa.certificatePem()))
        assertArrayEquals(hubCa.certificate.encoded, CaBootstrap.fetchVerifiedCa(endpoint().baseUrl, hubFp))
    }

    @Test
    fun bootstrap_rejectsCaThatDoesNotMatchFingerprint() = runTest {
        serve(leaf(otherCa))
        server.enqueue(MockResponse().setBody(otherCa.certificatePem()))
        try {
            CaBootstrap.fetchVerifiedCa(endpoint().baseUrl, hubFp)
            fail("Expected a pin mismatch")
        } catch (_: CaPinMismatchException) {
        }
    }

    @Test
    fun bootstrap_rejectsMitmServingGenuineCaPem() = runTest {
        // An interceptor relays the real CA PEM but presents its own certificate.
        serve(leaf(otherCa))
        server.enqueue(MockResponse().setBody(hubCa.certificatePem()))
        try {
            CaBootstrap.fetchVerifiedCa(endpoint().baseUrl, hubFp)
            fail("The presented chain does not chain to the pinned CA")
        } catch (_: CertificateException) {
        }
    }

    @Test
    fun bearerToken_onlyOnAuthenticatedPaths() {
        serve(leaf(hubCa))
        repeat(3) { server.enqueue(MockResponse().setBody("{}")) }
        val client = HubClientFactory.pinnedClient(endpoint(), hubCa.certificate.encoded, hubFp) { "secret-token" }
        listOf("/api/v1/status", "/api/v1/pair", "/api/v1/ca").forEach {
            client.newCall(Request.Builder().url(server.url(it)).build()).execute().close()
        }
        assertEquals("Bearer secret-token", server.takeRequest().getHeader("Authorization"))
        assertNull(server.takeRequest().getHeader("Authorization"))
        assertNull(server.takeRequest().getHeader("Authorization"))
    }
}
