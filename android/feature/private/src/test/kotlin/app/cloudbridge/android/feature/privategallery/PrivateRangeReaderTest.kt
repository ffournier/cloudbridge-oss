// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The video data source's reader: ranged, sequential, memory only, no cache or reuse. */
class PrivateRangeReaderTest {
    private val video = ByteArray(10_000) { (it * 31 % 256).toByte() }
    private val fetches = mutableListOf<Pair<Long, Int>>()
    private var totalOverride: Long? = null

    private fun fetch(start: Long, max: Int): PrivateRange {
        fetches += start to max
        val end = minOf(start + max, video.size.toLong()).toInt()
        val bytes = if (start >= video.size) ByteArray(0) else video.copyOfRange(start.toInt(), end)
        return PrivateRange(start, bytes, totalOverride ?: video.size.toLong(), "video/quicktime", true)
    }

    private fun readAll(r: PrivateRangeReader, step: Int = 777): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(step)
        while (true) {
            val n = r.read(buf, 0, buf.size)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun readsTheWholeVideoInChunks() {
        val r = PrivateRangeReader(::fetch, chunkBytes = 4096)
        assertEquals(10_000L, r.open(0, null))
        assertArrayEquals(video, readAll(r))
        assertEquals(listOf(0L to 4096, 4096L to 4096, 8192L to 4096), fetches)
        r.close()
    }

    @Test
    fun seekOpensAtThePositionWithABoundedLength() {
        val r = PrivateRangeReader(::fetch, chunkBytes = 4096)
        assertEquals(1000L, r.open(5000, 1000))
        assertArrayEquals(video.copyOfRange(5000, 6000), readAll(r, step = 300))
        assertEquals(listOf(5000L to 4096), fetches)
        // A second open (ExoPlayer seek) fetches again: nothing from the previous chunk is reused.
        assertEquals(10_000L - 9000, r.open(9000, null))
        assertArrayEquals(video.copyOfRange(9000, 10_000), readAll(r))
        assertEquals(9000L to 4096, fetches.last())
    }

    @Test
    fun lengthBeyondTheEndIsClamped() {
        val r = PrivateRangeReader(::fetch, chunkBytes = 4096)
        assertEquals(500L, r.open(9500, 5000))
        assertEquals(500, readAll(r).size)
    }

    @Test
    fun aChangedOriginalFailsInsteadOfMixingFiles() {
        val r = PrivateRangeReader(::fetch, chunkBytes = 4096)
        r.open(0, null)
        r.read(ByteArray(4096), 0, 4096)
        totalOverride = 12_345
        try {
            r.read(ByteArray(10), 0, 10)
            fail("mixed two originals")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("changed"))
        }
    }

    @Test
    fun closeWipesTheHeldChunk() {
        var held: ByteArray? = null
        val r = PrivateRangeReader({ s, m -> fetch(s, m).also { held = it.bytes } }, chunkBytes = 4096)
        r.open(0, null)
        r.read(ByteArray(10), 0, 10)
        r.close()
        assertTrue("chunk zeroed on close", held!!.all { it == 0.toByte() })
    }

    @Test
    fun denialPropagates() {
        val r = PrivateRangeReader({ _, _ -> throw IOException("denied", PrivateDeniedException(PrivateDenial.SESSION_ENDED)) })
        try {
            r.open(0, null)
            fail("opened")
        } catch (e: IOException) {
            assertTrue(e.cause is PrivateDeniedException)
        }
    }
}
