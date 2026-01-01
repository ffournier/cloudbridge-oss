// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ProtocolException

class HostClassifierAndLimitsTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun privateIpv4RangesAreAccepted() {
        listOf("10.20.30.40", "172.16.0.1", "172.31.255.255", "192.168.1.10", "127.0.0.1", "169.254.10.1", "100.96.0.5")
            .forEach { assertEquals(it, HostScope.PRIVATE_NETWORK, HostClassifier.classify(it)) }
    }

    @Test
    fun publicIpv4IsFlagged() {
        listOf("8.8.8.8", "172.32.0.1", "172.15.0.1", "192.169.0.1", "100.128.0.1", "1.1.1.1")
            .forEach { assertEquals(it, HostScope.PUBLIC, HostClassifier.classify(it)) }
    }

    @Test
    fun ipv6() {
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("::1"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("fe80::1"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("fd12:3456::10"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("[fc00::1]"))
        assertEquals(HostScope.PUBLIC, HostClassifier.classify("2001:4860:4860::8888"))
    }

    @Test
    fun namesBySuffixOnly() {
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("hub.lan"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("spark.local"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("localhost"))
        assertEquals(HostScope.PUBLIC, HostClassifier.classify("hub.example.com"))
        assertEquals(HostScope.PUBLIC, HostClassifier.classify("lan.example.com"))
        assertEquals(HostScope.PUBLIC, HostClassifier.classify("evil-local"))
    }

    @Test
    fun selfHostingPrivateSuffixes() {
        // RFC 8375 home networks and the ICANN-reserved private TLD, as the hub's netpolicy and doctor accept them.
        listOf("hub.home.arpa", "nas.internal", "HUB.HOME.ARPA.", "photos.lan")
            .forEach { assertEquals(it, HostScope.PRIVATE_NETWORK, HostClassifier.classify(it)) }
        // Look-alikes and overlay names that may be public DNS stay PUBLIC (explicit confirmation needed).
        listOf("home.arpa.example.com", "evil-internal", "internal", "hub.tailnet.ts.net", "hubhome.arpa")
            .forEach { assertEquals(it, HostScope.PUBLIC, HostClassifier.classify(it)) }
        // Tailscale/Twingate addresses (100.64.0.0/10) and IPv4-mapped literals.
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("100.64.0.1"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("100.127.255.254"))
        assertEquals(HostScope.PRIVATE_NETWORK, HostClassifier.classify("::ffff:192.168.1.2"))
        assertEquals(HostScope.PUBLIC, HostClassifier.classify("::ffff:8.8.8.8"))
    }

    @Test
    fun pairingInfoExposesScopeAndSuffixCheck() {
        val fp = "0123456789abcdef".repeat(4)
        val info = PairingUriParser.parseOrThrow("cloudbridge://pair?v=1&host=fd00::5&port=8640&code=ABCD1234EF&ca=$fp")
        assertEquals("fd00::5", info.host)
        assertEquals(HostScope.PRIVATE_NETWORK, info.scope)
        assertEquals("89abcdef", info.fingerprintSuffix)
        assertTrue(info.suffixMatches("89AB CDEF"))
        assertFalse(info.suffixMatches("89abcdee"))
        assertFalse(PairingUriParser.parse("cloudbridge://pair?v=1&host=fd00::zz&port=8640&code=ABCD1234EF&ca=$fp").isSuccess)
    }

    @Test
    fun hubIds() {
        assertTrue(HubIds.isValid("ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
        assertTrue(HubIds.isValid("u-1_x"))
        assertFalse(HubIds.isValid("../etc"))
        assertFalse(HubIds.isValid("a/b"))
        assertFalse(HubIds.isValid(""))
        assertFalse(HubIds.isValid("a".repeat(65)))
        assertFalse(HubIds.isValid("a%2e"))
    }

    @Test
    fun invalidIdIsRejectedBeforeAnyRequest() = runTest {
        server.start()
        val api = HubApiClient(server.url("/"), OkHttpClient())
        try {
            api.asset("../../api/v1/me")
            fail("expected rejection")
        } catch (_: ProtocolException) {
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun oversizedJsonIsRefused() = runTest {
        val big = Buffer().apply { repeat(9 * 1024) { writeUtf8("x".repeat(1024)) } }
        server.enqueue(MockResponse().setBody(big))
        server.start()
        val api = HubApiClient(server.url("/"), OkHttpClient())
        try {
            api.albums()
            fail("expected size cap")
        } catch (_: ProtocolException) {
        }
    }
}
