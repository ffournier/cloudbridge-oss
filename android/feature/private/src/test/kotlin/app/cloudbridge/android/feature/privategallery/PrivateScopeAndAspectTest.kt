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
import org.junit.Test

/** Automated review findings 1 and 2: the effective scope only narrows; video aspects are always finite. */
class PrivateScopeAndAspectTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun initialScopeIsAllOnlyForAnExactAllGrant() {
        assertEquals("all", PrivateScope.initial("all"))
        for (s in listOf("synthetic", "ALL", "", "everything", null)) assertEquals("synthetic", PrivateScope.initial(s))
    }

    @Test
    fun scopeOnlyNarrows() {
        assertEquals("synthetic", PrivateScope.narrow("all", "synthetic"))
        assertEquals("synthetic", PrivateScope.narrow("synthetic", "all")) // never widens
        assertEquals("synthetic", PrivateScope.narrow("synthetic", "garbage"))
        assertEquals("all", PrivateScope.narrow("all", "all"))
        assertEquals("all", PrivateScope.narrow("all", "garbage"))
        assertEquals("all", PrivateScope.narrow("all", null))
        // A sequence of responses can end only in synthetic once any of them said so.
        var s = PrivateScope.initial("all")
        for (r in listOf("all", "synthetic", "all", "all")) s = PrivateScope.narrow(s, r)
        assertEquals("synthetic", s)
    }

    @Test
    fun pagingForwardsOnlyKnownScopes() = runTest {
        val seen = mutableListOf<String>()
        val src = PrivatePagingSource(PrivateHubClient(server.url("/"), OkHttpClient()).content(TestGrants.grant(scope = "all"))) { seen += it }
        for (scope in listOf("\"everything\"", "\"\"", "null", "\"synthetic\"", "\"all\"")) {
            server.enqueue(MockResponse().setBody("""{"items":[],"total":0,"scope":$scope}"""))
            src.load(PagingSource.LoadParams.Refresh(null, 10, false))
        }
        assertEquals(listOf("synthetic", "all"), seen)
    }

    @Test
    fun videoAspectIsAlwaysFiniteAndPositive() {
        assertEquals(16f / 9f, privateVideoAspect(1920, 1080, 1f), 1e-4f)
        assertEquals(4f / 3f * 1.5f, privateVideoAspect(1440, 1080, 1.5f), 1e-4f)
        for (par in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -2f)) {
            assertEquals("bad pixel ratio $par falls back to square pixels", 16f / 9f, privateVideoAspect(1920, 1080, par), 1e-4f)
        }
        for ((w, h) in listOf(0 to 1080, 1920 to 0, -1 to 5, 5 to -1)) {
            assertEquals(DEFAULT_VIDEO_ASPECT, privateVideoAspect(w, h, 1f))
        }
        for (a in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -1f)) assertEquals(DEFAULT_VIDEO_ASPECT, privateVideoAspect(a))
        assertEquals(10f, privateVideoAspect(100_000, 1, 1f))
        assertEquals(0.1f, privateVideoAspect(1, 100_000, 1f))
        // width × ratio overflows to +Infinity: the finite fallback, never Infinity, reaches aspectRatio().
        assertEquals(DEFAULT_VIDEO_ASPECT, privateVideoAspect(1000, 1, Float.MAX_VALUE))
    }
}
