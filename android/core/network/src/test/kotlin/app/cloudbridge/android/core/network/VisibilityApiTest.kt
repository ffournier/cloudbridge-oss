// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** docs/api-reference.md §5b on the wire: /visibility, /visibility/policy, /assets/revoked, typed 423, 404/423 observer. */
class VisibilityApiTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun api(client: OkHttpClient = OkHttpClient()) = HubApiClient(server.url("/"), client)

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val expiredBody = """{"error":{"code":"visibility_expired","message":"verify first"}}"""

    @Test
    fun stepUpKeyDigest_present_null_orAbsent_areDistinguished() = runTest {
        val digest = "ab".repeat(32)
        server.enqueue(json(200, """{"policy":"balanced","window_s":86400,"stepup_key_sha256":"$digest"}"""))
        api().visibility().info.let {
            assertTrue(it.stepUpKeyReported)
            assertEquals(digest, it.stepUpKeySha256)
        }
        server.enqueue(json(200, """{"policy":"strict","window_s":900,"stepup_key_sha256":null}"""))
        api().visibility().info.let {
            assertTrue("explicit null = hub has no key for this device", it.stepUpKeyReported)
            assertNull(it.stepUpKeySha256)
        }
        server.enqueue(json(200, """{"policy":"strict","window_s":900}"""))
        assertFalse("older hub: not reported", api().visibility().info.stepUpKeyReported)
    }

    @Test
    fun visibilityAndPolicyAndRevoked_parseAndSend() = runTest {
        server.enqueue(
            json(200, """{"policy":"strict","window_s":900,"verified_at":"2026-11-26T10:00:00Z","expired":false,"revoke_seq":7,"disclosure":"d"}""")
                .setHeader("Date", "Thu, 26 Nov 2026 10:00:05 GMT"),
        )
        val hv = api().visibility()
        val v = hv.info
        assertEquals("strict", v.policy)
        assertEquals(900L, v.windowS)
        assertEquals("2026-11-26T10:00:00Z", v.verifiedAt)
        assertEquals(7L, v.revokeSeq)
        assertEquals("hub Date header is captured (M1)", java.time.Instant.parse("2026-11-26T10:00:05Z").toEpochMilli(), hv.hubDateMs)
        assertEquals("/api/v1/visibility", server.takeRequest().path)

        // Tightening: no nonce, no signature on the wire.
        server.enqueue(json(200, """{"policy":"strict","window_s":900,"verified_at":"2026-11-26T10:00:00Z"}"""))
        api().setVisibilityPolicy("strict", extendedConsent = false)
        assertEquals("""{"policy":"strict","extended_consent":false}""", server.takeRequest().body.readUtf8())

        // Relaxing: challenge, then the signed PUT.
        server.enqueue(json(200, """{"nonce":"n0nce","expires_at":"2026-11-26T10:02:00Z"}"""))
        assertEquals("n0nce", api().visibilityChallenge().nonce)
        val challenge = server.takeRequest()
        assertEquals("POST", challenge.method)
        assertEquals("/api/v1/visibility/challenge", challenge.path)

        server.enqueue(json(200, """{"policy":"extended","window_s":604800,"verified_at":null,"expired":true}"""))
        val changed = api().setVisibilityPolicy("extended", extendedConsent = true, nonce = "n0nce", signature = "c2ln")
        assertTrue(changed.info.expired)
        assertNull(changed.info.verifiedAt)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/v1/visibility/policy", put.path)
        assertEquals("""{"policy":"extended","extended_consent":true,"nonce":"n0nce","signature":"c2ln"}""", put.body.readUtf8())
        assertEquals("cloudbridge-relax:v1:extended:n0nce", StepUpMessage.relax("extended", "n0nce").toString(Charsets.UTF_8))

        server.enqueue(json(200, """{"ids":["AAA","BBB"],"next_seq":12,"reset":false}"""))
        val page = api().revoked(since = 5, limit = 5000)
        assertEquals(listOf("AAA", "BBB"), page.ids)
        assertEquals(12L, page.nextSeq)
        assertFalse(page.reset)
        assertEquals("/api/v1/assets/revoked?since=5&limit=1000", server.takeRequest().path) // limit capped
    }

    @Test
    fun conditionalPreview_sendsIfNoneMatch_and304IsNotModified_M4() = runTest {
        server.enqueue(MockResponse().setResponseCode(304))
        assertEquals(FetchOutcome.NotModified, api().fetchPreview("A1", ifNoneMatch = "\"e1\""))
        val req = server.takeRequest()
        assertEquals("\"e1\"", req.getHeader("If-None-Match"))
        assertEquals("no-cache", req.getHeader("Cache-Control"))
        // Unconditional fetches send no validator.
        server.enqueue(MockResponse().setHeader("Content-Type", "image/jpeg").setBody("x"))
        (api().fetchPreview("A1") as FetchOutcome.Ready).response.close()
        assertNull(server.takeRequest().getHeader("If-None-Match"))
    }

    @Test
    fun pairing_sendsTheStepUpPublicKey_onlyWhenPresent() = runTest {
        server.enqueue(json(201, """{"client_id":"c1","role":"device","token":"t"}"""))
        api().pair(app.cloudbridge.android.core.network.model.PairRequest("CODE", "Phone", "android", "0.2.0", stepUpPublicKey = "TUZrd0V3"))
        assertTrue(server.takeRequest().body.readUtf8().contains(""""stepup_public_key":"TUZrd0V3""""))
        server.enqueue(json(201, """{"client_id":"c1","role":"device","token":"t"}"""))
        api().pair(app.cloudbridge.android.core.network.model.PairRequest("CODE", "Phone", "android", "0.2.0"))
        assertFalse(server.takeRequest().body.readUtf8().contains("stepup_public_key"))
    }

    @Test
    fun status423_isTypedOnEveryListingAndVisualCall() = runTest {
        val calls: List<suspend HubApi.() -> Unit> = listOf(
            { assets(null, 200, AssetFilter.ALL) },
            { byMonth() },
            { albums() },
            { asset("ASSET1") },
            { fetchPreview("ASSET1") },
            { fetchOriginal("ASSET1") },
        )
        for (call in calls) {
            server.enqueue(json(423, expiredBody))
            try {
                api().call()
                fail("423 must throw")
            } catch (e: VisibilityExpiredException) {
                assertEquals(423, e.status)
                assertEquals("visibility_expired", e.code)
            }
        }
        // Any 423 is treated as expiry even with an unexpected body (fail closed).
        server.enqueue(MockResponse().setResponseCode(423).setBody("locked"))
        try {
            api().albums()
            fail("423 must throw")
        } catch (e: VisibilityExpiredException) {
            assertEquals("visibility_expired", e.code)
        }
    }

    @Test
    fun interceptor_reports404OnAssetRoutes_and423Anywhere() {
        val gone = CopyOnWriteArrayList<String>()
        val routes = CopyOnWriteArrayList<AssetRoute>()
        var expired = 0
        val events = object : HubAssetEvents {
            override fun onAssetNotFound(id: String, route: AssetRoute) { gone += id; routes += route }
            override fun onVisibilityExpired() { expired++ }
        }
        val client = OkHttpClient.Builder().addInterceptor(VisibilityInterceptor(events)).build()
        fun get(path: String) = client.newCall(Request.Builder().url(server.url(path)).build()).execute().close()

        for (path in listOf("/api/v1/assets/T1/thumb", "/api/v1/assets/P1/preview", "/api/v1/assets/O1/original", "/api/v1/assets/D1")) {
            server.enqueue(json(404, """{"error":{"code":"not_found","message":""}}"""))
            get(path)
        }
        // Not asset ids: other routes, by-month, revoked, uploads, unsafe id.
        for (path in listOf("/api/v1/assets/summary/by-month", "/api/v1/assets/revoked", "/api/v1/uploads/U1", "/api/v1/jobs/J1", "/api/v1/assets/A1/other")) {
            server.enqueue(json(404, "{}"))
            get(path)
        }
        server.enqueue(json(423, expiredBody))
        get("/api/v1/assets/X1/thumb")
        server.enqueue(json(200, "{}"))
        get("/api/v1/assets/OK1/thumb")

        assertEquals(listOf("T1", "P1", "O1", "D1"), gone.toList())
        assertEquals(listOf(AssetRoute.THUMB, AssetRoute.PREVIEW, AssetRoute.ORIGINAL, AssetRoute.DETAIL), routes.toList())
        assertEquals(1, expired)
    }
}
