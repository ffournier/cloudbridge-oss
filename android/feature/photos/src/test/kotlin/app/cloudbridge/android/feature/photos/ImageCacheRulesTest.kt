// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import coil3.annotation.ExperimentalCoilApi
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review M2 (verified disk eviction) and the hub's `Cache-Control: private, no-cache` (always revalidate). */
class ImageCacheRulesTest {

    /** Coil's default write strategy never reads Options; it needs an Android Context to construct, so skip that. */
    private fun unusedOptions(): coil3.request.Options {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, coil3.request.Options::class.java) as coil3.request.Options
    }

    private class FakeDisk(vararg keys: String) : KeyedDiskCache {
        val entries = keys.toMutableSet()
        /** Keys whose removal fails while they stay present (e.g. an editor holds them). */
        val stuck = mutableSetOf<String>()
        var clears = 0
        override fun remove(key: String): Boolean = if (key in stuck) false else entries.remove(key)
        override fun contains(key: String) = key in entries
        override fun clear() { entries.clear(); clears++ }
    }

    @Test
    fun removedKeys_areGone_andAbsentKeysDoNotTriggerAClear() {
        val disk = FakeDisk("thumb:A1", "thumb:B2")
        assertFalse(DiskEviction.evict(disk, listOf("thumb:A1", "preview:A1", "original:A1")))
        assertEquals(setOf("thumb:B2"), disk.entries)
        assertEquals(0, disk.clears)
    }

    @Test
    fun aKeyThatSurvivesRemove_clearsTheWholeDiskCache() {
        val disk = FakeDisk("thumb:A1", "thumb:B2").apply { stuck += "thumb:A1" }
        assertTrue(DiskEviction.evict(disk, listOf("thumb:A1")))
        assertEquals(1, disk.clears)
        assertTrue(disk.entries.isEmpty())
    }

    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun cachedImages_areAlwaysRevalidatedWithTheHub() {
        val request = NetworkRequest(url = "https://hub.test:8640/api/v1/assets/A1/thumb", method = "GET", headers = NetworkHeaders.EMPTY)
        val cached = NetworkResponse(
            code = 200,
            headers = NetworkHeaders.Builder().set("ETag", "\"e1\"").set("Last-Modified", "Thu, 26 Nov 2026 10:00:00 GMT").build(),
        )
        val conditional = RevalidatingCacheStrategy.conditionalRequest(cached, request)
        assertEquals("the cached copy is never served as-is: a network request is made", request.url, conditional.url)
        assertEquals("\"e1\"", conditional.headers["If-None-Match"])
        assertEquals("Thu, 26 Nov 2026 10:00:00 GMT", conditional.headers["If-Modified-Since"])
        assertEquals("no-cache", conditional.headers["Cache-Control"])

        val noValidators = RevalidatingCacheStrategy.conditionalRequest(NetworkResponse(code = 200), request)
        assertNull(noValidators.headers["If-None-Match"])
        assertEquals("no-cache", noValidators.headers["Cache-Control"])
    }

    /**
     * The 304 half of the cache-header caveat, over HTTP: first download (200 + ETag, as the hub sends with
     * `Cache-Control: private, no-cache`), then a revalidation that the hub answers with 304. The strategy's write
     * result has no body, which tells Coil's NetworkFetcher to keep serving the cached bytes and only refresh the
     * metadata. (Coil's NetworkFetcher itself needs an Android Context, so it isn't run on the JVM.)
     */
    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun revalidation304_reusesTheCachedThumbnail() = kotlinx.coroutines.test.runTest {
        val server = okhttp3.mockwebserver.MockWebServer()
        try {
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
            server.enqueue(
                okhttp3.mockwebserver.MockResponse().setHeader("ETag", "\"e1\"").setHeader("Cache-Control", "private, no-cache")
                    .setHeader("Content-Type", "image/jpeg").setBody(okio.Buffer().write(jpeg)),
            )
            server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(304).setHeader("ETag", "\"e1\""))
            val http = okhttp3.OkHttpClient()
            val url = server.url("/api/v1/assets/A1/thumb").toString()
            fun toNetwork(r: okhttp3.Response) = NetworkResponse(
                code = r.code,
                headers = NetworkHeaders.Builder().apply { r.headers.forEach { (k, v) -> add(k, v) } }.build(),
            )

            val first = http.newCall(okhttp3.Request.Builder().url(url).build()).execute()
            assertEquals(jpeg.toList(), first.body?.bytes()?.toList())
            val cached = toNetwork(first)

            val conditional = RevalidatingCacheStrategy.conditionalRequest(cached, NetworkRequest(url = url, method = "GET", headers = NetworkHeaders.EMPTY))
            val revalidation = http.newCall(
                okhttp3.Request.Builder().url(conditional.url).apply { conditional.headers.asMap().forEach { (k, vs) -> vs.forEach { header(k, it) } } }.build(),
            ).execute()
            server.takeRequest()
            val second = server.takeRequest()
            assertEquals("\"e1\"", second.getHeader("If-None-Match"))
            assertEquals(304, revalidation.code)

            val result = RevalidatingCacheStrategy.write(cached, conditional, toNetwork(revalidation), unusedOptions())
            assertEquals(304, result.response!!.code)
            assertNull("no new body: the cached thumbnail bytes are reused", result.response!!.body)
        } finally {
            server.shutdown()
        }
    }
}
