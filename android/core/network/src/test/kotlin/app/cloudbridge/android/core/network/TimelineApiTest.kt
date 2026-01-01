// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** docs/api-reference.md §3 timeline navigation (`start_at`, `after`, `prev_cursor`) on the wire. Synthetic data only. */
class TimelineApiTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun api() = HubApiClient(server.url("/"), OkHttpClient())

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun startAt_and_after_areSentAlone_andPrevCursorIsParsed() = runTest {
        server.enqueue(json("""{"items":[{"id":"A1","created_at":"2019-03-30T10:00:00Z","media_type":"image"}],"next_cursor":"n1","prev_cursor":"p1"}"""))
        val page = api().assetsAnchored(200, AssetFilter.ALL, startAt = "2019-03-31T22:00:00Z")
        assertEquals("n1", page.nextCursor)
        assertEquals("p1", page.prevCursor)
        val url = server.takeRequest().requestUrl!!
        assertEquals("/api/v1/assets", url.encodedPath)
        assertEquals("2019-03-31T22:00:00Z", url.queryParameter("start_at"))
        assertEquals(setOf("start_at", "limit", "filter"), url.queryParameterNames)

        server.enqueue(json("""{"items":[],"next_cursor":null}"""))
        val up = api().assetsAnchored(900, AssetFilter.FAVORITES, albumId = "alb1", after = "p1")
        assertNull("absent prev_cursor = top reached", up.prevCursor)
        val u2 = server.takeRequest().requestUrl!!
        assertEquals("p1", u2.queryParameter("after"))
        assertEquals("500", u2.queryParameter("limit"))
        assertEquals("favorites", u2.queryParameter("filter"))
        assertEquals("alb1", u2.queryParameter("album_id"))
        assertNull(u2.queryParameter("cursor"))
    }

    @Test
    fun exactlyOneAnchorIsRequired() = runTest {
        for ((s, a) in listOf(null to null, "2019-01-01T00:00:00Z" to "p1")) {
            try {
                api().assetsAnchored(10, AssetFilter.ALL, startAt = s, after = a)
                fail("refused locally")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(0, server.requestCount)
    }
}
