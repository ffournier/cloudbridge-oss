// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import app.cloudbridge.android.core.network.model.AlbumsResponse
import app.cloudbridge.android.core.network.model.AssetDetail
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** docs/api-reference.md §3a (viewer extensions) and §9 (metadata search) on the wire. Synthetic data only. */
class ViewerApiTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun api() = HubApiClient(server.url("/"), OkHttpClient())

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun search_sendsOnlyTheGivenFilters_andParsesThePage() = runTest {
        server.enqueue(json(200, """{"items":[{"id":"A1","created_at":"2026-11-01T10:00:00Z","media_type":"image"}],"next_cursor":"c2"}"""))
        val q = SearchQuery(text = "  iPhone   2025 ", mediaType = "video", favoritesOnly = true, from = "2025-01-01T00:00:00Z", to = "2026-01-01T00:00:00Z", albumId = "alb1", hasLocation = true)
        val page = api().search(q, cursor = "c1", limit = 900)
        assertEquals(listOf("A1"), page.items.map { it.id })
        assertEquals("c2", page.nextCursor)
        val url = server.takeRequest().requestUrl!!
        assertEquals("/api/v1/search", url.encodedPath)
        assertEquals("iPhone 2025", url.queryParameter("q"))
        assertEquals("video", url.queryParameter("media_type"))
        assertEquals("true", url.queryParameter("favorite"))
        assertEquals("2025-01-01T00:00:00Z", url.queryParameter("from"))
        assertEquals("2026-01-01T00:00:00Z", url.queryParameter("to"))
        assertEquals("alb1", url.queryParameter("album_id"))
        assertEquals("true", url.queryParameter("has_location"))
        assertEquals("c1", url.queryParameter("cursor"))
        assertEquals("limit ≤ 500", "500", url.queryParameter("limit"))

        server.enqueue(json(200, """{"items":[],"next_cursor":null}"""))
        api().search(SearchQuery(text = "beach"), null, 50)
        val minimal = server.takeRequest().requestUrl!!
        assertEquals(setOf("q", "limit"), minimal.queryParameterNames)
    }

    @Test
    fun anEmptySearch_isNeverSent() = runTest {
        assertTrue(SearchQuery(text = "   ").isEmpty)
        try {
            api().search(SearchQuery(), null, 10)
            fail("empty query refused locally")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals(0, server.requestCount)
        assertEquals(SearchQuery.MAX_TEXT, SearchQuery(text = "x".repeat(500)).toParams()["q"]!!.length)
        assertNull("unknown media type dropped", SearchQuery(text = "a", mediaType = "audio").toParams()["media_type"])
    }

    @Test
    fun versions_tasks_andUnsupportedConnector() = runTest {
        server.enqueue(json(202, """{"task_id":"t-9","retry_after_s":3}"""))
        val pending = api().fetchOriginalVersion("A1", MediaVersion.CURRENT) as FetchOutcome.Pending
        assertTrue(pending.isTask)
        assertEquals(3, pending.retryAfterSeconds)
        assertEquals("/api/v1/assets/A1/original?version=current", server.takeRequest().path)

        server.enqueue(json(202, """{"job_id":"j-1","retry_after_s":2}"""))
        val job = api().fetchOriginal("A1") as FetchOutcome.Pending
        assertEquals("j-1", job.jobId)
        assertEquals(false, job.isTask)
        server.takeRequest()

        server.enqueue(json(503, """{"error":{"code":"connector_unsupported","message":"old"}}"""))
        assertEquals(FetchOutcome.ConnectorUnsupported, api().fetchLive("A1"))
        assertEquals("/api/v1/assets/A1/live?version=current", server.takeRequest().path)
        assertEquals(server.url("/api/v1/assets/A1/live?version=current").toString(), api().liveUrl("A1"))
    }

    @Test
    fun aLivePhoto404_isNotTreatedAsARevocation() {
        // `404 not_live` on /live (or a hub without the route) must never purge the asset.
        assertNull(VisibilityInterceptor.assetRouteOf("https://hub.test/api/v1/assets/A1/live?version=current".toHttpUrl()))
        assertNull(VisibilityInterceptor.assetRouteOf("https://hub.test/api/v1/search?q=a".toHttpUrl()))
        // Versioned originals are still the original route (a 404 there is a purge).
        assertEquals("A1" to AssetRoute.ORIGINAL, VisibilityInterceptor.assetRouteOf("https://hub.test/api/v1/assets/A1/original?version=current".toHttpUrl()))
    }

    @Test
    fun detailAndAlbums_parseTheTrackTwoFields_andOlderHubsStillParse() {
        val detail = HubJson.decodeFromString(
            AssetDetail.serializer(),
            """{"id":"A1","created_at":"2026-11-01T10:00:00Z","media_type":"image","subtypes":["live","spatial"],
               "exif":{"make":"SynthMake","model":"SynthCam 1","iso":100,"exposure":0.008,"aperture":1.8,"focal_length":6.9,
                       "focal_length_35mm":26,"exposure_bias":-0.7,"flash":false},
               "modified_at":"2026-11-02T10:00:00Z","has_adjustments":true,"has_live_video":true,"burst_id":null,
               "playback_style":"live_photo","source_type":"user_library","future_field":{"x":1},
               "place":{"name":"Synthville","admin1":"Synth Region","country_code":"XX","country":"Synthland","distance_km":1.4}}""",
        )
        assertEquals("Synthville", detail.place?.name)
        assertEquals(true, detail.hasLiveVideo)
        assertEquals(true, detail.hasAdjustments)
        assertEquals(false, detail.exif?.flash)
        assertEquals("26", detail.exif?.focalLength35mm?.content)
        val old = HubJson.decodeFromString(AssetDetail.serializer(), """{"id":"A1","created_at":"2026-11-01T10:00:00Z","media_type":"video"}""")
        assertNull(old.place)
        assertNull(old.hasLiveVideo)

        val albums = HubJson.decodeFromString(
            AlbumsResponse.serializer(),
            """{"albums":[{"id":"s1","title":"Slo-mo","kind":"smart","smart_type":"slomo","count":3},{"id":"f1","title":"Trips","kind":"folder"}]}""",
        ).albums
        assertEquals("slomo", albums[0].smartType)
        assertNull(albums[1].smartType)
    }
}
