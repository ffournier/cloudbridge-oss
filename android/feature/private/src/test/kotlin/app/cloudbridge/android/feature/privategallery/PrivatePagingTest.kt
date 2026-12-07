// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import androidx.paging.PagingSource
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivatePagingTest {
    private val server = MockWebServer()
    private val source by lazy { PrivatePagingSource(PrivateHubClient(server.url("/"), OkHttpClient()).content(TestGrants.grant())) }

    @After
    fun tearDown() = server.shutdown()

    private fun id(n: Int): String = ("a".repeat(24) + "%02d".format(n).map { 'a' + (it - '0') }.joinToString("")).take(26)

    private fun page(ids: List<String>, total: Int) =
        """{"items":[${ids.joinToString(",") { """{"id":"$it","created_at":"2026-11-01T10:00:00Z","media_type":"photo","width":4,"height":3}""" }}],"total":$total}"""

    private fun refresh(size: Int) = PagingSource.LoadParams.Refresh<Int>(null, size, false)
    private fun append(key: Int, size: Int) = PagingSource.LoadParams.Append(key, size, false)

    @Test
    fun offsetPagingWalksToTheEnd() = runTest {
        server.enqueue(MockResponse().setBody(page(listOf(id(1), id(2)), total = 3)))
        server.enqueue(MockResponse().setBody(page(listOf(id(3)), total = 3)))

        val first = source.load(refresh(2)) as PagingSource.LoadResult.Page
        assertEquals(2, first.data.size)
        assertNull(first.prevKey)
        assertEquals(2, first.nextKey)
        server.takeRequest().requestUrl!!.let {
            assertEquals("/api/v1/private/assets", it.encodedPath)
            assertEquals("0", it.queryParameter("offset"))
            assertEquals("2", it.queryParameter("limit"))
        }

        val second = source.load(append(2, 2)) as PagingSource.LoadResult.Page
        assertEquals(1, second.data.size)
        assertNull("last page", second.nextKey)
        assertEquals("2", server.takeRequest().requestUrl!!.queryParameter("offset"))
    }

    @Test
    fun invalidIdsAreDroppedButOffsetAdvancesByWhatTheHubSent() = runTest {
        server.enqueue(MockResponse().setBody(page(listOf(id(1), "NOT-VALID", id(2)), total = 10)))
        val result = source.load(refresh(3)) as PagingSource.LoadResult.Page
        assertEquals(2, result.data.size)
        assertEquals(3, result.nextKey)
        assertTrue(result.data.none { it.id == "NOT-VALID" })
        assertTrue(result.data.first().createdAtMs != null)
    }

    @Test
    fun effectiveScopeFromTheListBodyIsReported() = runTest {
        val scopes = mutableListOf<String>()
        val src = PrivatePagingSource(PrivateHubClient(server.url("/"), OkHttpClient()).content(TestGrants.grant(scope = "all"))) { scopes += it }
        server.enqueue(MockResponse().setBody("""{"items":[],"total":0,"scope":"synthetic"}"""))
        src.load(refresh(10))
        assertEquals(listOf("synthetic"), scopes)
    }

    @Test
    fun emptyAlbum() = runTest {
        server.enqueue(MockResponse().setBody("""{"items":[],"total":0}"""))
        val result = source.load(refresh(120)) as PagingSource.LoadResult.Page
        assertTrue(result.data.isEmpty())
        assertNull(result.nextKey)
    }

    @Test
    fun connectorOfflineMapsToOfflineState() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"connector_offline","message":"Mac offline"}}"""))
        val result = source.load(refresh(120)) as PagingSource.LoadResult.Error
        assertEquals(PrivateErrorKind.OFFLINE, classifyPrivateError(result.throwable))
    }

    @Test
    fun timeoutMapsToRetryState() = runTest {
        server.enqueue(MockResponse().setResponseCode(504).setBody("""{"error":{"code":"timeout","message":"x"}}"""))
        val result = source.load(refresh(120)) as PagingSource.LoadResult.Error
        assertEquals(PrivateErrorKind.TIMEOUT, classifyPrivateError(result.throwable))
    }

    @Test
    fun tlsFailureIsNeverClassifiedAsNetwork() {
        val pin = javax.net.ssl.SSLPeerUnverifiedException("pin")
        assertEquals(PrivateErrorKind.OTHER, classifyPrivateError(pin))
        val refusedAfterPin = java.net.ConnectException("refused").apply { addSuppressed(pin) }
        assertEquals(PrivateErrorKind.OTHER, classifyPrivateError(refusedAfterPin))
        assertEquals(PrivateErrorKind.NETWORK, classifyPrivateError(java.net.ConnectException("refused")))
        assertEquals(PrivateErrorKind.TIMEOUT, classifyPrivateError(java.net.SocketTimeoutException("slow")))
    }

    @Test
    fun privateUnavailableMapsToRetryState() = runTest {
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":{"code":"private_unavailable","message":"x"}}"""))
        val result = source.load(refresh(120)) as PagingSource.LoadResult.Error
        assertEquals(PrivateErrorKind.UNAVAILABLE, classifyPrivateError(result.throwable))
    }

    @Test
    fun errorsCarryNoIdsOrUrls() = runTest {
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"code":"connector_offline","message":"x"}}"""))
        val result = source.load(refresh(120)) as PagingSource.LoadResult.Error
        val text = result.throwable.toString()
        assertTrue(text, !text.contains("http") && !text.contains("/api/"))
        assertNull(result.throwable.cause)
    }
}
