// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.random.Random

/** Grid thumbnails retry transient relay failures instead of staying blank. Synthetic ids and bytes only. */
class PrivateRetryTest {
    private val server = MockWebServer()
    private val id = "abcdefghijklmnopqrstuvwxyz".take(20) + "234567"
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xdb.toByte(), 1, 2, 3)
    private val denials = mutableListOf<PrivateDenial>()
    private val grant = TestGrants.grant()
    private val content by lazy {
        PrivateHubClient(server.url("/"), OkHttpClient()).content(grant) { denials += it }
    }
    private val sleeps = mutableListOf<Long>()
    private val retry = PrivateRetry(random = Random(7), sleep = { sleeps += it })

    @After
    fun tearDown() = server.shutdown()

    private fun error(code: Int, err: String, retryAfter: String? = null) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json")
            .setBody("""{"error":{"code":"$err","message":"x"}}""")
            .apply { if (retryAfter != null) setHeader("Retry-After", retryAfter) }

    private fun image() = MockResponse().setResponseCode(200).setHeader("Content-Type", "image/jpeg")
        .setBody(Buffer().write(jpeg))

    @Test
    fun busyThumbnailIsRetriedWithBackoffAndThenShown() = runTest {
        // The Fold case: the Mac was busy, the hub answered 503 busy; the tile must fill in, not stay blank.
        server.enqueue(error(503, "busy", retryAfter = "1"))
        server.enqueue(error(504, "timeout"))
        server.enqueue(image())
        val bytes = privateImageBytes(content, PrivateImage(id, PrivateImage.Kind.THUMB), retry)
        assertArrayEquals(jpeg, bytes)
        assertEquals(3, server.requestCount)
        assertEquals(2, sleeps.size)
        assertTrue("honours Retry-After", sleeps[0] >= 1000)
        assertTrue("backs off", sleeps[1] >= PrivateRetry.BASE_DELAY_MS * 2)
        assertTrue(denials.isEmpty())
        assertFalse(grant.revoked)
        repeat(3) {
            val req = server.takeRequest()
            assertEquals("/api/v1/private/assets/$id/thumb", req.path)
            assertEquals(TestGrants.TOKEN, req.getHeader(PrivateHubClient.SESSION_HEADER))
            assertTrue(req.getHeader("Cache-Control").orEmpty().contains("no-store"))
        }
    }

    @Test
    fun previewIsRetriedToo() = runTest {
        server.enqueue(error(503, "busy"))
        server.enqueue(image())
        assertArrayEquals(jpeg, privateImageBytes(content, PrivateImage(id, PrivateImage.Kind.PREVIEW), retry))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun givesUpAfterAFewAttempts() = runTest {
        repeat(PrivateRetry.MAX_ATTEMPTS + 2) { server.enqueue(error(503, "busy")) }
        try {
            privateImageBytes(content, PrivateImage(id, PrivateImage.Kind.THUMB), retry)
            fail("must give up")
        } catch (e: HubHttpException) {
            assertEquals(503, e.status)
        }
        assertEquals(PrivateRetry.MAX_ATTEMPTS, server.requestCount)
        assertEquals(PrivateRetry.MAX_ATTEMPTS - 1, sleeps.size)
        assertTrue(sleeps.all { it <= PrivateRetry.MAX_DELAY_MS })
    }

    @Test
    fun denialsAreNeverRetriedAndLockAtOnce() = runTest {
        server.enqueue(error(503, "connector_offline"))
        server.enqueue(image())
        try {
            privateImageBytes(content, PrivateImage(id, PrivateImage.Kind.THUMB), retry)
            fail("denial must surface")
        } catch (e: PrivateDeniedException) {
            assertEquals(PrivateDenial.MAC_OFFLINE, e.denial)
        }
        assertEquals(1, server.requestCount)
        assertTrue(sleeps.isEmpty())
        assertEquals(listOf(PrivateDenial.MAC_OFFLINE), denials)
        assertTrue(grant.revoked)
    }

    @Test
    fun genericFailureIsNotRetried() = runTest {
        server.enqueue(error(502, "private_unavailable"))
        server.enqueue(image())
        try {
            privateImageBytes(content, PrivateImage(id, PrivateImage.Kind.THUMB), retry)
            fail("502 must surface")
        } catch (e: HubHttpException) {
            assertEquals(502, e.status)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun classification() {
        assertTrue(PrivateRetry.isRetryable(HubHttpException(503, "busy", "x", 1)))
        assertTrue(PrivateRetry.isRetryable(HubHttpException(504, "timeout", "x", null)))
        assertTrue(PrivateRetry.isRetryable(HubHttpException(429, "rate_limited", "x", 2)))
        assertTrue(PrivateRetry.isRetryable(IOException("reset")))
        assertFalse(PrivateRetry.isRetryable(HubHttpException(502, "private_unavailable", "x", null)))
        assertFalse(PrivateRetry.isRetryable(HubHttpException(404, "not_found", "x", null)))
        assertFalse(PrivateRetry.isRetryable(HubHttpException(400, "invalid", "x", null)))
        for (d in PrivateDenial.entries) assertFalse(PrivateRetry.isRetryable(PrivateDeniedException(d)))
        assertFalse(PrivateRetry.isRetryable(ProtocolException("bad")))
        assertFalse("pinning failures are not retried", PrivateRetry.isRetryable(SSLPeerUnverifiedException("pin")))
        // The same pin failure behind a refused fallback address (OkHttp reports the last address tried).
        val refusedAfterPinFailure = java.net.ConnectException("refused").apply { addSuppressed(SSLPeerUnverifiedException("pin")) }
        assertFalse("pinning failures are not retried", PrivateRetry.isRetryable(refusedAfterPinFailure))
        assertTrue(PrivateRetry.isRetryable(java.net.ConnectException("refused")))
        assertFalse(PrivateRetry.isRetryable(IllegalStateException()))
    }

    @Test
    fun delaysGrowAndStayBounded() {
        val r = PrivateRetry(random = Random(1))
        val d = (1..6).map { r.delayMs(it, null) }
        assertTrue(d[0] in PrivateRetry.BASE_DELAY_MS..PrivateRetry.BASE_DELAY_MS * 5 / 4)
        assertTrue(d[1] >= PrivateRetry.BASE_DELAY_MS * 2)
        assertTrue(d.all { it <= PrivateRetry.MAX_DELAY_MS })
        assertEquals(PrivateRetry.MAX_DELAY_MS, r.delayMs(1, 3600))   // a huge Retry-After is capped
    }
}
