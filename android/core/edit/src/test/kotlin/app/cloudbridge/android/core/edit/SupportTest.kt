// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** History, video plan, histogram, image diff and the GPU uniform contract. */
class SupportTest {
    @Test fun `undo and redo with slider previews`() {
        var h = EditHistory.of(0)
        assertFalse(h.canUndo)
        h = h.preview(1).preview(2).preview(3) // one drag
        assertTrue(h.canUndo)
        h = h.commit()
        assertEquals(1, h.depth)
        h = h.commit(10)
        assertEquals(10, h.current)
        h = h.undo()
        assertEquals(3, h.current)
        h = h.undo()
        assertEquals(0, h.current)
        assertFalse(h.canUndo)
        assertTrue(h.canRedo)
        h = h.redo()
        assertEquals(3, h.current)
        // A new edit clears redo.
        h = h.commit(7)
        assertFalse(h.canRedo)
        // An uncommitted preview is undone first, without consuming history.
        h = h.preview(99)
        h = h.undo()
        assertEquals(7, h.current)
        assertEquals(2, h.depth)
    }

    @Test fun `history is bounded and commits of the same value are ignored`() {
        var h = EditHistory.of(0, limit = 5)
        for (i in 1..20) h = h.commit(i)
        assertEquals(5, h.depth)
        h = h.commit(20)
        assertEquals(5, h.depth)
    }

    @Test fun `video plan from a recipe`() {
        val p = VideoPlan.from(Recipe(geometry = Geometry(rotate90 = 90), video = VideoEdit(1_000, 4_000, true)), 10_000)
        assertEquals(VideoPlan(1_000, 4_000, 90, true), p)
        assertTrue(p.trims)
        val toEnd = VideoPlan.from(Recipe(video = VideoEdit(2_000, 10_000)), 10_000)
        assertEquals(VideoPlan.END_OF_SOURCE, toEnd.clipEndMs)
        assertTrue(VideoPlan.from(Recipe(), 5_000).isNoOp)
        listOf(
            Recipe(video = VideoEdit(9_800, null)), // < 500 ms left
            Recipe(video = VideoEdit(12_000, null)), // starts after the end
            Recipe(adjust = Adjustments(exposure = 1f)), // colour on video is not v1
        ).forEach { r ->
            try {
                VideoPlan.from(r, 10_000); fail("expected rejection of $r")
            } catch (e: RecipeException) {
                assertEquals("invalid_value", e.reason)
            }
        }
    }

    @Test fun `histogram counts and clipping`() {
        val img = RgbImage(4, 1, intArrayOf(Synthetic.rgb(0, 0, 0), Synthetic.rgb(255, 255, 255), Synthetic.rgb(128, 64, 32), Synthetic.rgb(128, 64, 32)))
        val h = Histogram.of(img)
        assertEquals(4L, h.total)
        assertEquals(2, h.red[128])
        assertEquals(2, h.green[64])
        assertEquals(1, h.luma[255])
        assertEquals(0.25f to 0.25f, h.clipping())
        assertEquals(2, h.displayMax())
        assertEquals(2L, Histogram.of(img, step = 2).total)
    }

    @Test fun `image diff metrics`() {
        val a = Synthetic.solid(10, 10, Synthetic.rgb(100, 100, 100))
        val b = RgbImage(10, 10, a.argb.copyOf()).also { it.argb[0] = Synthetic.rgb(140, 100, 100) }
        val d = ImageDiff.of(a, b)
        assertEquals(40, d.maxAbs)
        assertEquals(40.0 / 300, d.meanAbs, 1e-9)
        assertTrue(d.within(ImageDiff.GPU_PREVIEW))
        assertFalse(d.within(ImageDiff.GOLDEN))
        assertTrue(ImageDiff.of(a, a).within(ImageDiff.GOLDEN))
    }

    @Test fun `every AGSL uniform is bound and every bound value is declared`() {
        val u = GpuUniforms.of(Recipe(filter = Filter("cb.vivid", 50f)), 400, 300, 200, 150)
        assertEquals(declared(AgslShaders.COLOR), u.color.mapValues { it.value.size })
        assertEquals(declared(AgslShaders.SPATIAL), u.spatial.mapValues { it.value.size })
        assertEquals(AgslShaders.COLOR_CHILDREN, children(AgslShaders.COLOR))
        assertEquals(AgslShaders.SPATIAL_CHILDREN, children(AgslShaders.SPATIAL))
        assertEquals(BuiltInLuts.SIZE.toFloat(), u.color.getValue("lutSize")[0])
        assertEquals(0.5f, u.color.getValue("lutStrength")[0])
        val none = GpuUniforms.of(Recipe.IDENTITY, 400, 300, 200, 150)
        assertEquals(0f, none.color.getValue("lutStrength")[0])
        assertEquals(2f, none.color.getValue("lutSize")[0])
    }

    @Test fun `GPU uniforms carry the same numbers as the CPU renderer`() {
        val r = Recipe(geometry = Geometry(rotate90 = 90, straighten = 5f, crop = CropRect(0.1f, 0.1f, 0.5f, 0.5f)),
            adjust = Adjustments(exposure = 1f, blacks = 20f, whites = -30f, sharpen = 50f, vignette = -50f))
        val u = GpuUniforms.of(r, 400, 300, 120, 160)
        val p = ColorParams.from(r.adjust)
        val m = GeometryPlan(r.geometry, 400, 300).outputToSource(120, 160)
        assertEquals(m.a.toFloat(), u.color.getValue("rowX")[0])
        assertEquals(m.f.toFloat(), u.color.getValue("rowY")[2])
        assertEquals(p.gainR, u.color.getValue("gain")[0])
        assertEquals(p.blackPoint, u.color.getValue("blackPoint")[0])
        assertEquals(p.whitePoint, u.color.getValue("whitePoint")[0])
        assertEquals(p.sharpen * ColorParams.SHARPEN_STRENGTH, u.spatial.getValue("sharpen")[0])
        assertEquals(p.vignette * ColorParams.VIGNETTE_STRENGTH, u.spatial.getValue("vignette")[0])
        // The shader embeds the same constants.
        assertTrue(AgslShaders.COLOR.contains("float3(${ColorParams.LUMA_R}, ${ColorParams.LUMA_G}, ${ColorParams.LUMA_B})"))
        assertTrue(AgslShaders.COLOR.contains("${ColorParams.TONE_STRENGTH} *"))
    }

    @Test fun `calibration recipes are valid and cover every stage`() {
        val chart = Calibration.chart()
        assertEquals(256, chart.width)
        Calibration.recipes.forEach { (name, r) ->
            assertEquals(name, emptyList<String>(), RecipeCodec.validate(r))
            val plan = GeometryPlan(r.geometry, chart.width, chart.height)
            assertTrue(name, CropMath.fits(r.geometry.crop, r.geometry.straighten, plan.frame))
        }
        val all = Calibration.recipes.map { it.second }
        assertTrue(all.any { it.geometry.straighten != 0f })
        assertTrue(all.any { it.filter != null })
        assertTrue(all.any { it.adjust.sharpen > 0f && it.adjust.vignette != 0f })
        assertTrue(Adjustment.entries.all { a -> all.any { it.adjust.get(a) != 0f } })
    }

    private fun declared(src: String): Map<String, Int> =
        Regex("""uniform float(\d)? (\w+);""").findAll(src).associate { it.groupValues[2] to (it.groupValues[1].toIntOrNull() ?: 1) }

    private fun children(src: String): List<String> = Regex("""uniform shader (\w+);""").findAll(src).map { it.groupValues[1] }.toList()
}
