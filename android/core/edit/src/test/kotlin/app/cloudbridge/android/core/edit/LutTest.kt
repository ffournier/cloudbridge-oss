// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import app.cloudbridge.android.core.edit.Synthetic.channel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LutTest {
    private val identity = Lut3D.bake(17) { r, g, b, o -> o[0] = r; o[1] = g; o[2] = b }

    @Test fun `identity table returns its input`() {
        val out = FloatArray(3)
        val rnd = Random(7)
        repeat(500) {
            val r = rnd.nextFloat(); val g = rnd.nextFloat(); val b = rnd.nextFloat()
            identity.sample(r, g, b, out, 0)
            assertEquals(r, out[0], 1e-5f); assertEquals(g, out[1], 1e-5f); assertEquals(b, out[2], 1e-5f)
        }
        identity.sample(1f, 1f, 1f, out, 0)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), out, 1e-6f)
    }

    @Test fun `trilinear sampling interpolates between entries`() {
        // A table whose red output is the blue input: interpolation along blue must be linear.
        val swap = Lut3D.bake(5) { _, _, b, o -> o[0] = b; o[1] = 0f; o[2] = 0f }
        val out = FloatArray(3)
        swap.sample(0.3f, 0.6f, 0.37f, out, 0)
        assertEquals(0.37f, out[0], 1e-5f)
    }

    @Test fun `cube text round trip`() {
        val look = BuiltInLuts.byId("cb.golden")!!.lut
        val text = look.toCube("Golden")
        assertTrue(text.startsWith("# CloudBridge in-house LUT. CC0"))
        val parsed = Lut3D.parseCube(text)
        assertEquals(look.size, parsed.size)
        for (i in look.data.indices) assertEquals(look.data[i], parsed.data[i], 1e-6f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `1D tables are refused`() {
        Lut3D.parseCube("LUT_1D_SIZE 2\n0 0 0\n1 1 1\n")
    }

    @Test fun `atlas layout is r plus b times size, g down`() {
        val lut = Lut3D.bake(3) { r, g, b, o -> o[0] = r; o[1] = g; o[2] = b }
        val atlas = lut.toAtlasArgb()
        assertEquals(27, atlas.size)
        val p = atlas[2 * 9 + 1 + 2 * 3] // r = 1, g = 2, b = 2
        assertEquals(128, channel(p, 0))
        assertEquals(255, channel(p, 1))
        assertEquals(255, channel(p, 2))
    }

    @Test fun `built-in looks have unique stable ids and distinct results`() {
        val ids = BuiltInLuts.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it.startsWith("cb.") })
        val chart = Synthetic.chart(48, 32)
        val renders = BuiltInLuts.all.map { look ->
            CpuRenderer.render(chart, Recipe(filter = Filter(look.id)), 48, 32).argb.toList()
        }
        assertEquals("every look renders differently", renders.size, renders.toSet().size)
        renders.forEach { assertNotEquals(chart.argb.toList(), it) }
    }

    @Test fun `baking is deterministic`() {
        BuiltInLuts.all.forEach { look ->
            val again = Lut3D.bake(BuiltInLuts.SIZE, look.fn)
            assertArrayEquals(look.id, look.lut.data, again.data, 0f)
        }
    }

    @Test fun `monochrome looks are neutral`() {
        listOf("cb.mono", "cb.noir").forEach { id ->
            val out = CpuRenderer.render(Synthetic.chart(), Recipe(filter = Filter(id)), 96, 64)
            out.argb.forEach { p ->
                assertTrue(id, kotlin.math.abs(channel(p, 0) - channel(p, 1)) <= 1 && kotlin.math.abs(channel(p, 1) - channel(p, 2)) <= 1)
            }
        }
    }

    @Test fun `filter strength blends linearly and zero is identity`() {
        val chart = Synthetic.chart()
        assertArrayEquals(chart.argb, CpuRenderer.render(chart, Recipe(filter = Filter("cb.sepia", 0f)), 96, 64).argb)
        val full = CpuRenderer.render(chart, Recipe(filter = Filter("cb.sepia", 100f)), 96, 64)
        val half = CpuRenderer.render(chart, Recipe(filter = Filter("cb.sepia", 50f)), 96, 64)
        for (i in chart.argb.indices step 37) for (ch in 0 until 3) {
            val expected = (channel(chart.argb[i], ch) + channel(full.argb[i], ch)) / 2f
            assertEquals(expected, channel(half.argb[i], ch).toFloat(), 1.01f)
        }
    }
}
