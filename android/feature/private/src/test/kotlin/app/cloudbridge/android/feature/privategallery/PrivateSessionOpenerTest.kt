// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** End to end against a fake hub: a real P-256 signature over the §5a payload, verified the way the hub does. */
class PrivateSessionOpenerTest {
    private val server = MockWebServer()
    private val nonce = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQ".take(43)

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun payloadUsesTheDistinctDomainAndClientBinding() {
        assertArrayEquals(
            "cloudbridge-private:v1:c-1:$nonce".toByteArray(Charsets.UTF_8),
            PrivateSessionPayload.of("c-1", nonce),
        )
        assertFalse(String(PrivateSessionPayload.of("c-1", nonce)).startsWith("cloudbridge-relax"))
        for (bad in listOf("", "a:b", "a b", "x".repeat(65))) {
            try {
                PrivateSessionPayload.of(bad, nonce)
                fail("accepted client id '$bad'")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun signatureVerifiesWithTheRegisteredKey() = runTest {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(
            MockResponse().setResponseCode(201).setHeader("Content-Type", "application/json")
                .setBody("""{"session":"${TestGrants.TOKEN}","scope":"synthetic","idle_timeout_s":300}"""),
        )
        val opener = PrivateSessionOpener(PrivateHubClient(server.url("/"), OkHttpClient()), "client-7") { payload ->
            Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(payload) }.sign()
        }
        val r = opener.open()
        assertTrue(r is UnlockResult.Opened)
        server.takeRequest()
        val body = server.takeRequest().body.readUtf8()
        val sigB64 = Regex("\"signature\":\"([^\"]+)\"").find(body)!!.groupValues[1]
        val ok = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(kp.public)
            update("cloudbridge-private:v1:client-7:$nonce".toByteArray())
        }.verify(Base64.getDecoder().decode(sigB64))
        assertTrue("hub-side verification of the session signature", ok)
        val relax = Signature.getInstance("SHA256withECDSA").apply {
            initVerify(kp.public)
            update("cloudbridge-relax:v1:balanced:$nonce".toByteArray())
        }.verify(Base64.getDecoder().decode(sigB64))
        assertFalse("not valid as a policy-relax signature", relax)
    }

    @Test
    fun refusalMessagesNeverLeakSecrets() = runTest {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"nonce":"$nonce"}"""))
        server.enqueue(MockResponse().setResponseCode(423).setBody("""{"error":{"code":"visibility_expired","message":"x"}}"""))
        val r = PrivateSessionOpener(PrivateHubClient(server.url("/"), OkHttpClient()), "c") { byteArrayOf(1) }.open()
        r as UnlockResult.Refused
        assertTrue(r.message.contains("Reconnect your Mac"))
        assertFalse(r.message.contains(nonce))
    }

    @Test
    fun challengeFailureNeverPrompts() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"not_found","message":"x"}}"""))
        var prompted = false
        val r = PrivateSessionOpener(PrivateHubClient(server.url("/"), OkHttpClient()), "c") { prompted = true; byteArrayOf(1) }.open()
        assertTrue(r is UnlockResult.Refused)
        assertFalse(prompted)
        assertEquals(1, server.requestCount)
    }
}
