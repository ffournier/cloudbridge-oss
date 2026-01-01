// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ProtocolException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** docs/api-reference.md §5a v2 client. Synthetic bytes, ids and tokens only. */
class PrivateHubClientTest {
    private val server = MockWebServer()
    private val id = "abcdefghijklmnopqrstuvwxyz".take(20) + "234567" // 26 chars of [a-z2-7]
    private val nonce = "N".repeat(43)
    private val client by lazy { PrivateHubClient(server.url("/"), OkHttpClient()) }
    private val denials = mutableListOf<PrivateDenial>()
    private val grant = TestGrants.grant()
    private val content by lazy { client.content(grant) { denials += it } }

    @After
    fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun error(code: Int, err: String) = json("""{"error":{"code":"$err","message":"x"}}""", code)

    @Test
    fun privateIdValidation() {
        assertTrue(PrivateIds.isValid(id))
        for (bad in listOf(id.uppercase(), id.dropLast(1), id + "a", id.dropLast(1) + "1", id.dropLast(1) + "8", "../" + id.drop(3), "")) {
            assertFalse(bad, PrivateIds.isValid(bad))
        }
        assertFalse(PrivateIds.isValid(null))
    }

    @Test
    fun invalidIdIsRejectedBeforeAnyRequestAndNotEchoed() = runTest {
        for (bad in listOf("a/b", id.uppercase(), "..", "1".repeat(26))) {
            try {
                content.thumb(bad)
                fail("accepted $bad")
            } catch (e: ProtocolException) {
                assertFalse(e.message.orEmpty().contains(bad))
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun challengeThenSessionSendsTheSignatureAndNoSessionHeader() = runTest {
        server.enqueue(json("""{"nonce":"$nonce","expires_at":"2026-11-27T10:02:00Z"}"""))
        server.enqueue(
            json(
                """{"session":"${TestGrants.TOKEN}","scope":"synthetic","idle_timeout_s":300,""" +
                    """"idle_expires_at":"x","expires_at":"y"}""",
                201,
            ),
        )
        val challenge = client.challenge()
        assertEquals(nonce, challenge.nonce)
        assertFalse(challenge.toString().contains(nonce))
        val sig = byteArrayOf(0x30, 0x44, 1, 2, 3)
        val g = client.openSession(challenge, sig)
        assertEquals("synthetic", g.scope)
        assertFalse(g.toString().contains(TestGrants.TOKEN))

        val c = server.takeRequest()
        assertEquals("POST", c.method)
        assertEquals("/api/v1/private/challenge", c.requestUrl!!.encodedPath)
        assertTrue(c.getHeader("Cache-Control")!!.contains("no-store"))
        val s = server.takeRequest()
        assertEquals("/api/v1/private/session", s.requestUrl!!.encodedPath)
        assertNull("no session header before a session exists", s.getHeader(PrivateHubClient.SESSION_HEADER))
        val body = Json.parseToJsonElement(s.body.readUtf8()).jsonObject
        assertEquals(nonce, body["nonce"]!!.jsonPrimitive.content)
        assertArrayEquals(sig, Base64.getDecoder().decode(body["signature"]!!.jsonPrimitive.content))
    }

    @Test
    fun sessionOpenRefusalsAreClassified() = runTest {
        val cases = listOf(
            error(403, "stepup_failed") to PrivateDenial.FORBIDDEN,
            error(423, "visibility_expired") to PrivateDenial.VISIBILITY_UNVERIFIED,
            error(503, "connector_offline") to PrivateDenial.MAC_OFFLINE,
        )
        for ((resp, expected) in cases) {
            server.enqueue(resp)
            try {
                client.openSession(PrivateChallenge(nonce), byteArrayOf(1))
                fail("opened")
            } catch (e: PrivateDeniedException) {
                assertEquals(expected, e.denial)
            }
        }
    }

    @Test
    fun malformedSessionOrScopeIsRejected() = runTest {
        server.enqueue(json("""{"session":"short","scope":"synthetic"}""", 201))
        server.enqueue(json("""{"session":"${TestGrants.TOKEN}","scope":"everything"}""", 201))
        repeat(2) {
            try {
                client.openSession(PrivateChallenge(nonce), byteArrayOf(1))
                fail("accepted")
            } catch (e: ProtocolException) {
                // expected
            }
        }
    }

    @Test
    fun contentCallsCarrySessionHeaderAndNoStore() = runTest {
        server.enqueue(json("""{"items":[],"total":0,"scope":"synthetic"}"""))
        server.enqueue(MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(byteArrayOf(-1, -40, -1, 1))))
        server.enqueue(MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(byteArrayOf(-1, -40, -1, 2))))
        content.assets(0, 10)
        content.thumb(id)
        content.preview(id)
        val paths = listOf("/api/v1/private/assets", "/api/v1/private/assets/$id/thumb", "/api/v1/private/assets/$id/preview")
        for (p in paths) {
            val r = server.takeRequest()
            assertEquals(p, r.requestUrl!!.encodedPath)
            assertEquals(TestGrants.TOKEN, r.getHeader(PrivateHubClient.SESSION_HEADER))
            assertTrue(r.getHeader("Cache-Control")!!.contains("no-store"))
        }
    }

    @Test
    fun deleteSessionRevokesLocallyFirstAndNeverThrows() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        val g = TestGrants.grant()
        client.closeSession(g)
        val r = server.takeRequest()
        assertEquals("DELETE", r.method)
        assertEquals(TestGrants.TOKEN, r.getHeader(PrivateHubClient.SESSION_HEADER))
        // A revoked grant can never reach content again: no request is made.
        try {
            client.content(g).thumb(id)
            fail("revoked grant used")
        } catch (e: PrivateDeniedException) {
            assertEquals(PrivateDenial.SESSION_ENDED, e.denial)
        }
        assertEquals(1, server.requestCount)
        server.shutdown()
        client.closeSession(TestGrants.grant()) // hub unreachable: still no exception
    }

    @Test
    fun denialsRevokeTheGrantAndSignalTheLock() = runTest {
        val cases = listOf(
            error(401, "private_session_invalid") to PrivateDenial.SESSION_ENDED,
            error(423, "visibility_expired") to PrivateDenial.VISIBILITY_UNVERIFIED,
            error(503, "connector_offline") to PrivateDenial.MAC_OFFLINE,
        )
        for ((resp, expected) in cases) {
            denials.clear()
            val g = TestGrants.grant()
            val c = client.content(g) { denials += it }
            server.enqueue(resp)
            try {
                c.assets(0, 10)
                fail("no denial")
            } catch (e: PrivateDeniedException) {
                assertEquals(expected, e.denial)
            }
            assertEquals(listOf(expected), denials)
            val before = server.requestCount
            try {
                c.thumb(id)
                fail("revoked grant used")
            } catch (e: PrivateDeniedException) {
                assertEquals(PrivateDenial.SESSION_ENDED, e.denial)
            }
            assertEquals("no request after a denial", before, server.requestCount)
        }
    }

    @Test
    fun busyAndTimeoutAreRetryableNotDenials() = runTest {
        server.enqueue(error(503, "busy"))
        server.enqueue(error(504, "timeout"))
        for (n in 0..1) {
            try {
                content.thumb(id)
                fail("ok")
            } catch (e: HubHttpException) {
                assertTrue(e.isRetryable)
            }
        }
        assertTrue(denials.isEmpty())
        assertFalse(grant.revoked)
    }

    private fun range(bytes: ByteArray, start: Long, total: Long, type: String = "image/heic") =
        MockResponse().setResponseCode(206)
            .setHeader("Content-Type", type)
            .setHeader("Content-Range", "bytes $start-${start + bytes.size - 1}/$total")
            .setBody(Buffer().write(bytes))

    @Test
    fun originalIsAssembledFromRangesInMemory() = runTest {
        val total = PrivateHubClient.CHUNK_BYTES * 2 + 10
        val data = ByteArray(total) { (it % 251).toByte() }
        var pos = 0
        while (pos < total) {
            val n = minOf(PrivateHubClient.CHUNK_BYTES, total - pos)
            server.enqueue(range(data.copyOfRange(pos, pos + n), pos.toLong(), total.toLong()))
            pos += n
        }
        val out = content.original(id)
        assertArrayEquals(data, out.bytes)
        assertEquals("image/heic", out.contentType)
        assertFalse(out.isVideo)
        val ranges = (0 until 3).map { server.takeRequest(1, TimeUnit.SECONDS)!! }
        assertEquals("bytes=0-${PrivateHubClient.CHUNK_BYTES - 1}", ranges[0].getHeader("Range"))
        assertEquals("bytes=${PrivateHubClient.CHUNK_BYTES}-${2 * PrivateHubClient.CHUNK_BYTES - 1}", ranges[1].getHeader("Range"))
        assertTrue(ranges.all { it.getHeader(PrivateHubClient.SESSION_HEADER) == TestGrants.TOKEN })
        assertTrue(ranges.all { it.requestUrl!!.encodedPath == "/api/v1/private/assets/$id/original" })
    }

    @Test
    fun originalRangeValidation() = runTest {
        // Wrong start, missing Content-Range, disallowed type, short body, 200 instead of 206, too large total.
        server.enqueue(range(ByteArray(4), 5, 100))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Type", "image/jpeg").setBody("abcd"))
        server.enqueue(range(ByteArray(4), 0, 100, type = "text/html"))
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Type", "image/jpeg")
                .setHeader("Content-Range", "bytes 0-9/100").setBody("abcd"),
        )
        server.enqueue(MockResponse().setHeader("Content-Type", "image/jpeg").setBody("abcd"))
        repeat(5) {
            try {
                content.originalRange(id, 0)
                fail("accepted case $it")
            } catch (e: Exception) {
                assertTrue("case $it: $e", e is ProtocolException || e is HubHttpException)
            }
        }
        server.enqueue(range(ByteArray(4), 0, PrivateHubClient.MAX_ORIGINAL_IMAGE_BYTES + 1))
        try {
            content.original(id)
            fail("accepted oversize original")
        } catch (e: ProtocolException) {
            // expected
        }
    }

    @Test
    fun denialPayloadsMapExactly() {
        assertEquals(PrivateDenial.SESSION_ENDED, PrivateHubClient.denialOf(401, "private_session_required"))
        assertEquals(PrivateDenial.VISIBILITY_UNVERIFIED, PrivateHubClient.denialOf(423, "visibility_expired"))
        assertEquals(PrivateDenial.MAC_OFFLINE, PrivateHubClient.denialOf(503, "connector_offline"))
        assertNull(PrivateHubClient.denialOf(503, "busy"))
        assertNull(PrivateHubClient.denialOf(502, "private_unavailable"))
        assertNull(PrivateHubClient.denialOf(504, "timeout"))
    }
}
