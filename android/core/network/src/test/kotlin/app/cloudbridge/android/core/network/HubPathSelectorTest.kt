// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLHandshakeException

/** Selector behaviour with a fake network environment and fake probes (no real network). */
@OptIn(ExperimentalCoroutinesApi::class)
class HubPathSelectorTest {

    /** Records which network a socket was created for. */
    private class RecordingFactory(val name: String) : SocketFactory() {
        val created = AtomicInteger()
        override fun createSocket(): Socket = Socket().also { created.incrementAndGet() }
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
    }

    private val wifi = RecordingFactory("wifi")
    private val default = RecordingFactory("default")

    private class FakeEnv(var candidate: DirectCandidate?, var vpn: Boolean) : PathEnvironment {
        override fun direct() = candidate
        override fun defaultIsVpn() = vpn
    }

    private class FakeProber(var direct: ProbeOutcome, var fallback: ProbeOutcome) : PathProber {
        val directCalls = AtomicInteger()
        val fallbackCalls = AtomicInteger()

        /** When set, direct probes suspend until it completes (a slow evaluation). */
        @Volatile var gate: CompletableDeferred<Unit>? = null
        override suspend fun probe(socketFactory: SocketFactory?, timeoutMs: Long): ProbeOutcome {
            if (socketFactory == null) return fallback.also { fallbackCalls.incrementAndGet() }
            directCalls.incrementAndGet()
            gate?.await()
            return direct
        }
    }

    private fun TestScope.selector(env: PathEnvironment) =
        HubPathSelector(env, backgroundScope, { testScheduler.currentTime }, default)

    private fun wifiCandidate(id: String = "100") = DirectCandidate(id, "Wi-Fi", wifi)

    @Test
    fun startsOnDirect_andNewSocketsUseTheWifiNetwork() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        val routeChanges = AtomicInteger()
        sel.addRouteListener { routeChanges.incrementAndGet() }
        sel.setProber(FakeProber(ProbeOutcome.OK, ProbeOutcome.OK))
        runCurrent()
        assertEquals(HubPathStatus.Direct("Wi-Fi"), sel.status.value)
        sel.socketFactory.createSocket().close()
        assertEquals(1, wifi.created.get())
        assertEquals(0, default.created.get())
        assertEquals(1, routeChanges.get())
    }

    @Test
    fun directFails_usesTwingate_thenReturnsToLanByItself() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        val prober = FakeProber(ProbeOutcome.FAILED, ProbeOutcome.OK)
        sel.setProber(prober)
        runCurrent()
        assertEquals(HubPathStatus.Vpn(directBlocked = false), sel.status.value)
        sel.socketFactory.createSocket().close()
        assertEquals(1, default.created.get())

        prober.direct = ProbeOutcome.OK // back home / LAN healthy again
        advanceTimeBy(PathPolicy.FALLBACK_RECHECK_MS + 1)
        runCurrent()
        assertEquals(HubPathStatus.Direct("Wi-Fi"), sel.status.value)
        sel.socketFactory.createSocket().close()
        assertEquals(1, wifi.created.get())
    }

    @Test
    fun vpnWithoutBypass_isShownAndUsesTwingate() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        sel.setProber(FakeProber(ProbeOutcome.BIND_DENIED, ProbeOutcome.OK))
        runCurrent()
        assertEquals(HubPathStatus.Vpn(directBlocked = true), sel.status.value)
    }

    @Test
    fun noWifiAndNoVpn_isUnreachable() = runTest {
        val sel = selector(FakeEnv(null, vpn = false))
        val prober = FakeProber(ProbeOutcome.OK, ProbeOutcome.FAILED)
        sel.setProber(prober)
        runCurrent()
        assertEquals(HubPathStatus.Unreachable, sel.status.value)
        assertEquals("no physical network: no direct probe", 0, prober.directCalls.get())
    }

    @Test
    fun aFloodOfRequestFailuresIsCoalesced_andNeedsConfirmation() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        val prober = FakeProber(ProbeOutcome.OK, ProbeOutcome.OK)
        sel.setProber(prober)
        runCurrent()
        assertEquals(1, prober.directCalls.get())

        prober.direct = ProbeOutcome.FAILED
        advanceTimeBy(3_000)
        repeat(50) { sel.onTransportFailure() }
        runCurrent()
        assertEquals("50 failures, one evaluation", 2, prober.directCalls.get())
        assertEquals("one failure is not enough to leave the LAN", HubPathStatus.Direct("Wi-Fi"), sel.status.value)

        advanceTimeBy(PathPolicy.CONFIRM_DIRECT_FAILURE_MS + 1)
        runCurrent()
        assertEquals(3, prober.directCalls.get())
        assertEquals(HubPathStatus.Vpn(directBlocked = false), sel.status.value)
    }

    @Test
    fun failuresArrivingDuringASlowEvaluationAreNotQueued() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        val prober = FakeProber(ProbeOutcome.OK, ProbeOutcome.OK)
        sel.setProber(prober)
        runCurrent()
        assertEquals(1, prober.directCalls.get())

        advanceTimeBy(3_000)
        val gate = CompletableDeferred<Unit>()
        prober.gate = gate
        prober.direct = ProbeOutcome.FAILED
        sel.onTransportFailure() // starts an evaluation that hangs in its probe
        runCurrent()
        assertEquals(2, prober.directCalls.get())
        repeat(20) { sel.onTransportFailure() } // more failures while it is still running
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals("no evaluation queued behind the slow one", 2, prober.directCalls.get())
        repeat(20) { sel.onTransportFailure() } // and right after it ends (inside the 2 s gap)
        runCurrent()
        assertEquals(2, prober.directCalls.get())
    }

    @Test
    fun pairingWithADifferentHubResetsTheSelection() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        sel.setProber(FakeProber(ProbeOutcome.OK, ProbeOutcome.OK), hubKey = "10.0.0.10:8640/aa")
        runCurrent()
        assertEquals(HubPathStatus.Direct("Wi-Fi"), sel.status.value)

        // Same hub again (session rebuilt for the same credentials): selection kept.
        sel.setProber(FakeProber(ProbeOutcome.OK, ProbeOutcome.OK), hubKey = "10.0.0.10:8640/aa")
        sel.socketFactory.createSocket().close()
        assertEquals(1, wifi.created.get())
        runCurrent()

        // A different hub: the direct network is dropped at once and the status restarts from Checking.
        sel.setProber(FakeProber(ProbeOutcome.FAILED, ProbeOutcome.OK), hubKey = "10.0.0.200:8640/bb")
        assertEquals(HubPathStatus.Checking, sel.status.value)
        sel.socketFactory.createSocket().close()
        assertEquals(1, default.created.get())
        runCurrent()
        assertEquals(HubPathStatus.Vpn(directBlocked = false), sel.status.value)
    }

    @Test
    fun losingTheWifiNetworkStopsUsingItImmediately() = runTest {
        val env = FakeEnv(wifiCandidate(), vpn = true)
        val sel = selector(env)
        sel.setProber(FakeProber(ProbeOutcome.OK, ProbeOutcome.OK))
        runCurrent()
        env.candidate = null
        sel.onNetworkChanged()
        // Before the debounced re-probe runs, new sockets already go to the default route.
        sel.socketFactory.createSocket().close()
        assertEquals(1, default.created.get())
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(HubPathStatus.Vpn(directBlocked = false), sel.status.value)
    }

    @Test
    fun unpairing_returnsToTheDefaultRoute() = runTest {
        val sel = selector(FakeEnv(wifiCandidate(), vpn = true))
        sel.setProber(FakeProber(ProbeOutcome.OK, ProbeOutcome.OK))
        runCurrent()
        sel.setProber(null)
        runCurrent()
        assertEquals(HubPathStatus.Checking, sel.status.value)
        sel.socketFactory.createSocket().close()
        assertEquals(1, default.created.get())
    }

    @Test
    fun transportFailureClassification() {
        assertTrue(RouteFailureInterceptor.isTransportFailure(SocketTimeoutException("timeout")))
        assertTrue(RouteFailureInterceptor.isTransportFailure(java.net.ConnectException("refused")))
        assertTrue(RouteFailureInterceptor.isTransportFailure(SocketException("reset")))
        assertTrue(RouteFailureInterceptor.isTransportFailure(SSLHandshakeException("pin")))
        assertFalse(RouteFailureInterceptor.isTransportFailure(java.io.InterruptedIOException("Canceled")))
        assertFalse(RouteFailureInterceptor.isTransportFailure(IOException("File ended early")))
    }

    @Test
    fun bindDeniedDetection() {
        assertTrue(PinnedHealthProber.isBindDenied(SocketException("Binding socket to network 101 failed: EPERM (Operation not permitted)")))
        assertTrue(PinnedHealthProber.isBindDenied(IOException("wrapped", SocketException("EPERM"))))
        assertFalse(PinnedHealthProber.isBindDenied(SocketTimeoutException("connect timed out")))
    }

    // ---- PinnedHealthProber against a TLS MockWebServer ---------------------------------------------------------

    private val hubCa = HeldCertificate.Builder().certificateAuthority(0).commonName("CloudBridge Test CA").build()
    private val otherCa = HeldCertificate.Builder().certificateAuthority(0).commonName("Other CA").build()

    private fun server(signer: HeldCertificate): MockWebServer {
        val leaf = HeldCertificate.Builder().commonName("hub").addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1").signedBy(signer).build()
        return MockWebServer().apply {
            useHttps(HandshakeCertificates.Builder().heldCertificate(leaf).build().sslSocketFactory(), false)
            // Bind to the IPv4 loopback explicitly: on some CI hosts `localhost` resolves to ::1, whose canonical name
            // (e.g. "ip6-localhost") is not in the test certificate.
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
    }

    /** Why the last probe was not OK (issue #92: the intermittent CI failure must show its cause). */
    private val notOk = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun prober(s: MockWebServer) = PinnedHealthProber(
        HubEndpoint("127.0.0.1", s.port),
        CaPinning.pinnedTrustManager(hubCa.certificate.encoded, CaPinning.sha256Hex(hubCa.certificate.encoded)),
        onNotOk = { notOk += it },
    )

    /** Delegates to the default factory, counting sockets: proves the probe used the path's factory. */
    private class CountingFactory : SocketFactory() {
        val created = AtomicInteger()
        private val d = getDefault()
        override fun createSocket(): Socket = d.createSocket().also { created.incrementAndGet() }
        override fun createSocket(host: String?, port: Int): Socket = d.createSocket(host, port)
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            d.createSocket(host, port, localHost, localPort)
        override fun createSocket(host: InetAddress?, port: Int): Socket = d.createSocket(host, port)
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            d.createSocket(address, port, localAddress, localPort)
    }

    @Test
    fun probe_okOnPinnedHub_usesThePathSocketFactory_andSendsNoToken() = runTest {
        val s = server(hubCa)
        try {
            s.enqueue(MockResponse().setBody("""{"ok":true}"""))
            val f = CountingFactory()
            assertEquals("probe not OK: $notOk", ProbeOutcome.OK, prober(s).probe(f, 2_000))
            assertEquals(1, f.created.get())
            val req = s.takeRequest()
            assertEquals("/healthz", req.path)
            assertEquals(null, req.getHeader("Authorization"))
        } finally {
            s.shutdown()
        }
    }

    @Test
    fun probe_failsOnAForeignServerAtTheSameAddress() = runTest {
        val s = server(otherCa)
        try {
            s.enqueue(MockResponse().setBody("""{"ok":true}"""))
            assertEquals(ProbeOutcome.FAILED, prober(s).probe(null, 2_000))
        } finally {
            s.shutdown()
        }
    }

    @Test
    fun probe_failsOnUnexpectedResponse() = runTest {
        val s = server(hubCa)
        try {
            s.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{}}"""))
            assertEquals(ProbeOutcome.FAILED, prober(s).probe(null, 2_000))
        } finally {
            s.shutdown()
        }
    }

    @Test
    fun pinnedClientWithPaths_routesSocketsThroughTheSelector_andKeepsPinning() = runTest {
        val s = server(otherCa)
        try {
            val sel = selector(FakeEnv(null, vpn = false))
            val client: OkHttpClient = HubClientFactory.pinnedClient(
                HubEndpoint(s.hostName, s.port),
                hubCa.certificate.encoded,
                CaPinning.sha256Hex(hubCa.certificate.encoded),
                paths = sel,
            ) { "secret-token" }
            s.enqueue(MockResponse().setBody("{}"))
            try {
                client.newCall(Request.Builder().url(s.url("/api/v1/status")).build()).execute().close()
                fail("a server outside the pinned CA must be rejected on every path")
            } catch (_: IOException) {
            }
            assertTrue("sockets come from the selector's factory", default.created.get() >= 1)
            assertSame(sel.socketFactory, client.socketFactory)
        } finally {
            s.shutdown()
        }
    }
}
