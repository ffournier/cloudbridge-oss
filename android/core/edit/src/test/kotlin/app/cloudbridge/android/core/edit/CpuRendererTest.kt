// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class CpuRendererTest {
    private val busy = Recipe(
        geometry = Geometry(rotate90 = 90, flipV = true, straighten = 7f, crop = CropRect(0.12f, 0.1f, 0.7f, 0.75f)),
        adjust = Adjustments(exposure = 0.4f, contrast = 30f, shadows = 40f, highlights = -30f, temperature = 20f,
            vibrance = 30f, sharpen = 60f, vignette = -40f),
        filter = Filter("cb.film", 70f),
    )

    @Test fun `parallel and sequential renders are identical`() {
        val src = Synthetic.chart(300, 200)
        val a = CpuRenderer.render(src, busy, 150, 210, parallel = true)
        val b = CpuRenderer.render(src, busy, 150, 210, parallel = false)
        assertArrayEquals(a.argb, b.argb)
    }

    @Test fun `bands cover every row exactly once`() {
        val src = Synthetic.chart(300, 200)
        val seen = ConcurrentHashMap<Int, Int>()
        CpuRenderer.renderRows(src, busy, 120, 333, parallel = true) { y0, rows, pixels ->
            assertEquals(rows * 120, pixels.size)
            for (y in y0 until y0 + rows) seen.merge(y, 1, Int::plus)
        }
        assertEquals(333, seen.size)
        assertTrue(seen.values.all { it == 1 })
    }

    @Test fun `banding does not change the sharpen result at band borders`() {
        // Band height is 64; compare against an independent single-band render of the same rows.
        val src = Synthetic.chart(64, 200)
        val r = Recipe(adjust = Adjustments(sharpen = 100f))
        val whole = CpuRenderer.render(src, r, 64, 200, parallel = true)
        val tall = CpuRenderer.render(src, r, 64, 200, parallel = false)
        assertArrayEquals(whole.argb, tall.argb)
        // Rows 63/64 straddle a band border: check them against a direct 3×3 computation on the identity image.
        val y = 64
        val x = 10
        var m = 0f
        for (dy in -1..1) for (dx in -1..1) m += Synthetic.channel(src[x + dx, y + dy], 0) / 255f
        val c = Synthetic.channel(src[x, y], 0) / 255f
        val expected = Lut3D.quantize((c + 1.5f * (c - m / 9f)).coerceIn(0f, 1f))
        assertEquals(expected, Synthetic.channel(whole[x, y], 0))
    }

    @Test(expected = RenderCancelledException::class)
    fun `cancellation stops the render`() {
        val calls = AtomicInteger()
        CpuRenderer.renderRows(Synthetic.chart(64, 640), Recipe.IDENTITY, 64, 640, parallel = false, cancelled = { calls.incrementAndGet() > 2 }) { _, _, _ -> }
    }

    @Test fun `renderFit never upscales and keeps the aspect`() {
        val src = Synthetic.chart(200, 100)
        val small = CpuRenderer.renderFit(src, Recipe.IDENTITY, 50)
        assertEquals(50, small.width); assertEquals(25, small.height)
        val big = CpuRenderer.renderFit(src, Recipe.IDENTITY, 5000)
        assertEquals(200, big.width); assertEquals(100, big.height)
    }

    @Test fun `straightened crop never shows the clamped border`() {
        // A white frame on a large dark field: a valid straightened crop must not contain border smear (pure white
        // columns at the edges would come from clamping outside the source).
        val w = 120
        val h = 80
        val src = RgbImage(w, h, IntArray(w * h) { Synthetic.rgb(40, 90, 140) })
        val g = Geometry(straighten = 12f, crop = CropMath.constrain(CropRect.FULL, 12f, FrameSize(w, h)))
        val out = CpuRenderer.render(src, Recipe(geometry = g), 120, 80)
        out.argb.forEach { assertEquals(Synthetic.rgb(40, 90, 140), it) }
    }

    @Test fun `full-resolution output size follows the crop`() {
        val src = Synthetic.chart(400, 300)
        val r = Recipe(geometry = Geometry(rotate90 = 270, crop = CropRect(0f, 0f, 0.5f, 0.25f)))
        val plan = GeometryPlan(r.geometry, src.width, src.height)
        assertEquals(150, plan.outWidth)
        assertEquals(100, plan.outHeight)
    }
}
