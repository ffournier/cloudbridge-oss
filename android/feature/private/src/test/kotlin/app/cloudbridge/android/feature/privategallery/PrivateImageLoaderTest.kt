// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import android.content.ContextWrapper
import coil3.request.CachePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class PrivateImageLoaderTest {
    private val api = PrivateHubClient("https://hub.invalid:8640/".toHttpUrl(), OkHttpClient()).content(TestGrants.grant())

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun privateLoaderHasNoDiskCacheAndSmallMemoryCache() {
        // Stub context: unit tests return default values for android.* calls.
        val loader = PrivateImageLoaderFactory.create(ContextWrapper(null), api)
        try {
            assertNull("private images must never have a disk cache", loader.diskCache)
            assertEquals(CachePolicy.DISABLED, loader.defaults.diskCachePolicy)
            assertEquals(PrivateImageLoaderFactory.MEMORY_CACHE_BYTES, loader.memoryCache!!.maxSize)
            assertTrue(PrivateImageLoaderFactory.MEMORY_CACHE_BYTES <= 32L * 1024 * 1024)
        } finally {
            PrivateImageLoaderFactory.destroy(loader)
        }
    }

    @Test
    fun destroyEmptiesTheMemoryCache() {
        val loader = PrivateImageLoaderFactory.create(ContextWrapper(null), api)
        PrivateImageLoaderFactory.destroy(loader)
        assertEquals(0L, loader.memoryCache!!.size)
        PrivateImageLoaderFactory.destroy(loader) // idempotent
    }

    @Test
    fun privateImageModelValidatesAndHidesTheId() {
        val id = "abcdefghijklmnopqrstuvwxyz".take(20) + "234567"
        for (kind in PrivateImage.Kind.entries) assertFalse(PrivateImage(id, kind).toString().contains(id))
        assertFalse(PrivateItem(id, null, false, 0, 0).toString().contains(id))
        try {
            PrivateImage("../../x", PrivateImage.Kind.PREVIEW)
            fail("invalid id accepted")
        } catch (e: java.net.ProtocolException) {
            // expected
        }
    }

    @Test
    fun originalsAreSubsampledToTheMaximumSide() {
        // 48 MP (8000×6000) → sample 2 (4000×3000), within 4096.
        assertEquals(2, privateSampleSize(8000, 6000, null, null, PrivateImageFetcher.MAX_ORIGINAL_SIDE))
        assertEquals(1, privateSampleSize(4032, 3024, null, null, PrivateImageFetcher.MAX_ORIGINAL_SIDE))
        assertEquals(4, privateSampleSize(12000, 9000, null, null, PrivateImageFetcher.MAX_ORIGINAL_SIDE))
        // Thumbnails decode down to the requested size.
        assertEquals(8, privateSampleSize(4032, 3024, 384, 288, Int.MAX_VALUE))
    }
}
