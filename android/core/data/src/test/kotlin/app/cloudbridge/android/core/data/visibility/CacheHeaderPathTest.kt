// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.visibility

import app.cloudbridge.android.core.network.VisibilityInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 404 half of the cache-header caveat, end to end over HTTP (MockWebServer → OkHttp → VisibilityInterceptor →
 * coordinator → purger). A revalidation that the hub answers with 404 evicts the cached thumbnail. A 404 on the
 * preview purges the asset everywhere. The 304 half is in `feature:photos` `ImageCacheRulesTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CacheHeaderPathTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun revalidation404OnThumb_evictsIt_and404OnPreview_purges() = runTest {
        val rows = FakeRows("A1", "B2")
        val caches = FakeCaches().apply { seed("A1", "B2") }
        val purger = AssetPurger(rows, caches)
        val visibility = VisibilityRepository(InMemoryVisibilityStore(), { null }, backgroundScope, FakeClock(), wipeComplete = true)
        val coordinator = VisibilityCoordinator({ visibility }, { error("unused") }, { purger }, backgroundScope)
        coordinator.start()
        val client = OkHttpClient.Builder().addInterceptor(VisibilityInterceptor(coordinator)).build()

        // Coil revalidates its cached thumbnail with the hub (RevalidatingCacheStrategy); the hub no longer has it.
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"not_found","message":""}}"""))
        client.newCall(
            Request.Builder().url(server.url("/api/v1/assets/A1/thumb")).header("If-None-Match", "\"e1\"").header("Cache-Control", "no-cache").build(),
        ).execute().close()
        assertEquals("\"e1\"", server.takeRequest().getHeader("If-None-Match"))
        runCurrent()
        assertFalse("cached thumbnail evicted", HubImageKeys.thumb("A1") in caches.disk)
        assertTrue("…but a thumb 404 is not a revocation", "A1" in rows.assets && "A1" !in purger.purgedIds)

        server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
        client.newCall(Request.Builder().url(server.url("/api/v1/assets/B2/preview")).build()).execute().close()
        runCurrent()
        assertFalse("B2" in rows.assets)
        assertTrue("B2" in purger.purgedIds)
        assertTrue(HubImageKeys.all("B2").none { it in caches.memory || it in caches.disk })
    }
}
