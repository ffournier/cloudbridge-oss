// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import app.cloudbridge.android.core.edit.Synthetic.channel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorPipelineTest {
    private fun renderPixel(color: Int, adjust: Adjustments): Int =
        CpuRenderer.render(Synthetic.solid(3, 3, color), Recipe(adjust = adjust), 3, 3, parallel = false)[1, 1]

    @Test fun `neutral parameters are exactly neutral`() {
        val p = ColorParams.from(Adjustments.NEUTRAL)
        assertEquals(1f, p.gainR, 1e-6f); assertEquals(1f, p.gainG, 1e-6f); assertEquals(1f, p.gainB, 1e-6f)
        val ramp = Synthetic.greyRamp()
        assertArrayEquals(ramp.argb, CpuRenderer.render(ramp, Recipe.IDENTITY, 256, 1).argb)
        val chart = Synthetic.chart()
        assertArrayEquals(chart.argb, CpuRenderer.render(chart, Recipe.IDENTITY, chart.width, chart.height).argb)
    }

    @Test fun `sRGB transfer functions invert each other`() {
        for (i in 0..255) {
            val c = i / 255f
            assertEquals(c, ColorMath.linearToSrgb(ColorMath.srgbToLinear(c)), 1e-5f)
        }
    }

    @Test fun `plus one EV doubles linear light`() {
        val grey = Synthetic.rgb(100, 100, 100)
        val out = renderPixel(grey, Adjustments(exposure = 1f))
        val expected = ColorMath.linearToSrgb(ColorMath.srgbToLinear(100 / 255f) * 2f)
        assertEquals(Lut3D.quantize(expected), channel(out, 0))
        assertEquals(channel(out, 0), channel(out, 1))
        assertEquals(channel(out, 1), channel(out, 2))
    }

    @Test fun `white balance shifts colour without changing grey luminance`() {
        val grey = Synthetic.rgb(128, 128, 128)
        val warm = renderPixel(grey, Adjustments(temperature = 60f))
        assertTrue("warmer is redder", channel(warm, 0) > channel(warm, 2))
        val cool = renderPixel(grey, Adjustments(temperature = -60f))
        assertTrue("cooler is bluer", channel(cool, 2) > channel(cool, 0))
        val magenta = renderPixel(grey, Adjustments(tint = 60f))
        assertTrue("positive tint is magenta", channel(magenta, 1) < channel(magenta, 0))
        // Luminance in linear light is preserved by the gain normalisation (within 8-bit rounding).
        fun linLuma(p: Int) = ColorParams.LUMA_R * ColorMath.srgbToLinear(channel(p, 0) / 255f) +
            ColorParams.LUMA_G * ColorMath.srgbToLinear(channel(p, 1) / 255f) +
            ColorParams.LUMA_B * ColorMath.srgbToLinear(channel(p, 2) / 255f)
        assertEquals(linLuma(grey), linLuma(warm), 0.006f)
        assertEquals(linLuma(grey), linLuma(cool), 0.006f)
    }

    @Test fun `saturation minus 100 gives neutral grey, vibrance spares saturated colours`() {
        val red = Synthetic.rgb(200, 60, 40)
        val mono = renderPixel(red, Adjustments(saturation = -100f))
        assertEquals(channel(mono, 0), channel(mono, 1))
        assertEquals(channel(mono, 1), channel(mono, 2))
        val muted = Synthetic.rgb(130, 120, 110)
        val vivid = Synthetic.rgb(230, 40, 20)
        fun spread(p: Int) = maxOf(channel(p, 0), channel(p, 1), channel(p, 2)) - minOf(channel(p, 0), channel(p, 1), channel(p, 2))
        val mutedGain = spread(renderPixel(muted, Adjustments(vibrance = 80f))).toFloat() / spread(muted)
        val vividGain = spread(renderPixel(vivid, Adjustments(vibrance = 80f))).toFloat() / spread(vivid)
        assertTrue("vibrance boosts muted colours more ($mutedGain vs $vividGain)", mutedGain > vividGain)
    }

    @Test fun `every tone and colour slider keeps the grey ramp monotonic`() {
        val ramp = Synthetic.greyRamp()
        val tonal = Adjustment.entries - Adjustment.SHARPEN - Adjustment.VIGNETTE
        tonal.forEach { a ->
            for (v in listOf(a.range.min, a.range.min / 2, a.range.max / 2, a.range.max)) {
                val out = CpuRenderer.render(ramp, Recipe(adjust = Adjustments().with(a, v)), 256, 1)
                for (ch in 0 until 3) {
                    var prev = -1
                    for (x in 0 until 256) {
                        val c = channel(out[x, 0], ch)
                        assertTrue("${a.key}=$v not monotonic at $x (ch $ch)", c >= prev)
                        prev = c
                    }
                }
            }
        }
    }

    @Test fun `sliders move the picture in the documented direction`() {
        val mid = Synthetic.rgb(110, 110, 110)
        val dark = Synthetic.rgb(30, 30, 30)
        val bright = Synthetic.rgb(225, 225, 225)
        fun v(p: Int) = channel(p, 1)
        assertTrue(v(renderPixel(mid, Adjustments(exposure = 1f))) > v(mid))
        assertTrue(v(renderPixel(mid, Adjustments(exposure = -1f))) < v(mid))
        assertTrue(v(renderPixel(dark, Adjustments(shadows = 80f))) > v(dark))
        assertEquals(v(bright), v(renderPixel(bright, Adjustments(shadows = 80f))))
        assertTrue(v(renderPixel(bright, Adjustments(highlights = -80f))) < v(bright))
        assertEquals(v(dark), v(renderPixel(dark, Adjustments(highlights = -80f))))
        assertTrue(v(renderPixel(dark, Adjustments(blacks = 60f))) > v(dark))
        assertTrue(v(renderPixel(bright, Adjustments(whites = 60f))) > v(bright))
        assertTrue("contrast darkens darks", v(renderPixel(dark, Adjustments(contrast = 80f))) < v(dark))
        assertTrue("contrast brightens lights", v(renderPixel(bright, Adjustments(contrast = 80f))) > v(bright))
        assertTrue("negative contrast lifts darks", v(renderPixel(dark, Adjustments(contrast = -80f))) > v(dark))
    }

    @Test fun `vignette darkens corners, not the centre`() {
        val img = Synthetic.solid(41, 41, Synthetic.rgb(180, 180, 180))
        val out = CpuRenderer.render(img, Recipe(adjust = Adjustments(vignette = -100f)), 41, 41)
        assertEquals(180, channel(out[20, 20], 1))
        assertTrue(channel(out[0, 0], 1) < 60)
        val light = CpuRenderer.render(img, Recipe(adjust = Adjustments(vignette = 100f)), 41, 41)
        assertTrue(channel(light[0, 0], 1) > 180)
    }

    @Test fun `sharpen increases local contrast at an edge and leaves flat areas alone`() {
        val w = 16
        val img = RgbImage(w, 4, IntArray(w * 4) { i -> if (i % w < w / 2) Synthetic.rgb(80, 80, 80) else Synthetic.rgb(170, 170, 170) })
        val out = CpuRenderer.render(img, Recipe(adjust = Adjustments(sharpen = 100f)), w, 4)
        assertTrue(channel(out[w / 2 - 1, 1], 0) < 80)
        assertTrue(channel(out[w / 2, 1], 0) > 170)
        assertEquals(80, channel(out[2, 1], 0))
        assertEquals(170, channel(out[w - 3, 1], 0))
    }
}
